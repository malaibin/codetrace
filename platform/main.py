import asyncio
import json
import os
import re
import smtplib
import sqlite3
import threading
import time
import traceback
from contextlib import asynccontextmanager
from datetime import datetime
from email.message import EmailMessage
from typing import Literal

from fastapi import FastAPI, HTTPException, Request
from fastapi.responses import JSONResponse, StreamingResponse
from fastapi.staticfiles import StaticFiles
from pydantic import BaseModel, Field
from starlette.middleware.trustedhost import TrustedHostMiddleware

import diagnose as d
import store as s

change, rows = s.change, s.rows
incident_lock = threading.RLock()


def one(sql, params):
    found=rows(sql,params)
    if not found:
        raise HTTPException(404,"记录不存在")
    return found[0]


def enqueue(question,oid,parent=None,incident=None,mode="full"):
    return change("""INSERT INTO tasks(question,oid,created,status,parent,incident,mode)
                   VALUES(?,?,?,'queued',?,?,?)""",(question,oid,time.time(),parent,incident,mode))


def notify(incident,phase,summary):
    body=f"{summary}\n请核对存量订单。报告 http://127.0.0.1:18080/#events"
    change("""INSERT OR IGNORE INTO outbox(incident,phase,recipient,body,status)
              SELECT ?,?,recipient,?,'pending' FROM subscriptions WHERE enabled=1""",(incident,phase,body))


def mail():
    for msg in rows("SELECT * FROM outbox WHERE status='pending' AND retry<=?", (time.time(),)):
        change("UPDATE outbox SET status='sending' WHERE id=?",(msg["id"],))
        m=EmailMessage()
        m["Subject"]=f'CodeTrace · 事件 #{msg["incident"]} · {msg["phase"]}'
        m["From"]="codetrace@example.invalid"
        m["To"]=msg["recipient"]
        m["Message-ID"]=f'<notice-{msg["id"]}@codetrace.invalid>'
        m.set_content(msg["body"])
        status="sent"
        n=msg["tries"]
        try:
            with smtplib.SMTP(os.getenv("MAIL_HOST","mail"),int(os.getenv("MAIL_PORT","1025")),timeout=4) as conn:
                conn.send_message(m)
        except (TimeoutError,smtplib.SMTPServerDisconnected):
            status="unknown"
        except (OSError,smtplib.SMTPException):
            status="pending" if n<3 else "failed"
        change("UPDATE outbox SET status=?,tries=tries+1,retry=? WHERE id=?",
               (status,time.time()+[5,30,120,120][min(n,3)],msg["id"]))


def work():
    with s.db(True) as c:
        record=c.execute("SELECT * FROM tasks WHERE status='queued' ORDER BY id LIMIT 1").fetchone()
        if not record:
            return
        t=dict(record)
        c.execute("UPDATE tasks SET status='running' WHERE id=?",(t["id"],))
    try:
        report=d.investigate(t)
        state="complete"
    except Exception as e:
        traceback.print_exc()
        report={"title":"调查中断，请重试","cause":"unknown","action":"先核对业务记录，暂勿重复出票。",
                "notes":[type(e).__name__],"evidence":[],"trace":[],"cards":[],"mode":"降级"}
        state="failed"
    report["ms"]=round((time.time()-t["created"])*1000)
    if report["ms"]>60000:
        state="expired"
    change("UPDATE tasks SET status=?, report=? WHERE id=?",(state,s.dump(report),t["id"]))
    if t["incident"]:
        n=t["incident"]
        records=rows("SELECT service,name FROM alerts WHERE incident=?",(n,))
        notify(n,"首报",f'{report["title"]}\n{report["action"]}\n关联 {records}\n'+
               "\n".join(x["id"]+" "+x["text"] for x in report["evidence"] if x["source"] in ("同状态订单","Prometheus")))


def loop(stop,fn,seconds):
    while not stop.wait(seconds):
        try:
            fn()
        except Exception:
            traceback.print_exc()


@asynccontextmanager
async def lifespan(app):
    s.init()
    stop=threading.Event()
    for fn,delay in [(work,.12),(work,.12),(s.index,.4),(mail,.8)]:
        threading.Thread(target=loop,args=(stop,fn,delay),daemon=True).start()
    yield
    stop.set()


app=FastAPI(lifespan=lifespan,docs_url=None,redoc_url=None)
app.add_middleware(TrustedHostMiddleware,allowed_hosts=["localhost","127.0.0.1","platform","testserver"])


@app.middleware("http")
async def protect(request: Request,call_next):
    if request.method=="POST":
        if request.headers.get("origin") not in (None,"http://localhost:18080","http://127.0.0.1:18080"):
            return JSONResponse({"detail":"拒绝跨站操作"},403)
        if request.url.path=="/api/alerts/webhook":
            if request.headers.get("authorization")!="Bearer local-alertmanager":
                return JSONResponse({"detail":"告警来源不符"},403)
        elif not request.headers.get("content-type","").startswith("application/json"):
            return JSONResponse({"detail":"需要 JSON"},415)
    return await call_next(request)


class Question(BaseModel):
    question:str=Field(min_length=1,max_length=400)
    parent:int|None=None
    mode:Literal["full","ai","rules"]="full"


@app.post("/api/diagnoses",status_code=202)
def ask(q:Question):
    ids=set(re.findall(r"(?<![A-Z0-9])HO[0-9]{12,20}(?![0-9])",q.question.upper()))
    if not ids and q.parent:
        ids={one("SELECT oid FROM tasks WHERE id=?",(q.parent,))["oid"]}
    if len(ids)!=1:
        raise HTTPException(422,"请提供一个完整的 HO 订单号")
    return {"id":enqueue(q.question,ids.pop(),q.parent,mode=q.mode)}


@app.get("/api/diagnoses/{tid}")
def task(tid:int):
    t=one("SELECT * FROM tasks WHERE id=?",(tid,))
    t["report"]=json.loads(t["report"]) if t["report"] else None
    t["steps"]=rows("SELECT * FROM steps WHERE task=? ORDER BY id",(tid,))
    return t


@app.get("/api/diagnoses/{tid}/stream")
async def stream(tid:int,request:Request):
    start=int(request.headers.get("last-event-id","0"))
    async def events():
        last=start
        while True:
            obj=task(tid)
            for step in obj["steps"]:
                if step["id"]>last:
                    last=step["id"]
                    yield f'id: {last}\ndata: {s.dump(step)}\n\n'
            if obj["report"]:
                yield "event: done\ndata: {}\n\n"
                return
            await asyncio.sleep(.4)
    return StreamingResponse(events(),media_type="text/event-stream")


def event_time(stamp):
    return datetime.fromisoformat(stamp.replace("Z","+00:00")).timestamp()


@app.post("/api/alerts/webhook")
def alerts(payload:dict):
    with incident_lock:
        for a in payload.get("alerts",[]):
            lab=a["labels"]
            service,name=lab.get("service"),lab.get("alertname")
            if lab.get("env")!="demo" or (service,name) not in [
                    ("ticket","TicketPoolStarved"),("order","OrderIssueFailures")]:
                continue
            start=event_time(a["startsAt"])
            key=f'{a.get("fingerprint",name)}-{start}'
            known=rows("SELECT * FROM alerts WHERE key=?",(key,))
            if known:
                change("UPDATE alerts SET count=count+1 WHERE key=?",(key,))
                if a["status"]=="resolved" and known[0]["status"]=="firing":
                    inc=known[0]["incident"]
                    change("UPDATE alerts SET status='resolved' WHERE key=?",(key,))
                    if not rows("SELECT 1 FROM alerts WHERE incident=? AND status='firing'",(inc,)):
                        change("UPDATE incidents SET status='recovered',updated=? WHERE id=?",(time.time(),inc))
                        notify(inc,"技术恢复","告警已恢复，存量订单仍需业务复核。")
                continue
            if a["status"]!="firing":
                continue
            now=time.time()
            chains=d.related((start-30)*1000, min(now,start+90)*1000)
            oid=chains[-1]["order"] if chains else ""
            candidates=rows("""SELECT i.id,i.oid,a.service FROM incidents i JOIN alerts a ON i.id=a.incident
                WHERE i.status='active' AND abs(a.start-?)<=180 ORDER BY i.id DESC""",(start,))
            match=next((c for c in candidates if c["service"]==service or (
                "ticket" in d.TOPO["order"]["calls"] and c["oid"] in {r["order"] for r in chains}
                and rows("SELECT 1 FROM alerts WHERE incident=? AND abs(start-?)<=60",(c["id"],start)))),None)
            if match:
                inc=match["id"]
            else:
                inc=change("INSERT INTO incidents(opened,status,oid,updated) VALUES(?,'active',?,?)",(now,oid,now))
            change("INSERT INTO alerts VALUES(?,?,?,?,?,'firing',1)",(key,inc,name,service,start))
            if not match:
                if oid:
                    enqueue("监控触发 · "+name,oid,incident=inc)
                else:
                    notify(inc,"首报",name+" · 缺少共同调用证据，请分别排查。")
    return {"ok":True}


def incident_data(i):
    n=i["id"]
    i["alerts"]=rows("SELECT * FROM alerts WHERE incident=?",(n,))
    i["notices"]=rows("SELECT phase,recipient,status,tries FROM outbox WHERE incident=?",(n,))
    i["tasks"]=rows("SELECT id,status FROM tasks WHERE incident=?",(n,))
    return i


@app.get("/api/incidents/{n}")
def get_incident(n:int):
    return incident_data(one("SELECT * FROM incidents WHERE id=?",(n,)))


@app.post("/api/incidents/{n}/review")
def review(n:int):
    if get_incident(n)["status"]!="recovered":
        raise HTTPException(409,"技术故障尚未恢复")
    change("UPDATE incidents SET reviewed=1 WHERE id=?",(n,))
    return get_incident(n)


class Review(BaseModel):
    reviewer:str=Field(default="本地值班员",min_length=1,max_length=36)
    action:Literal["approve","withdraw","correct","retry"]="approve"
    title:str=Field(default="",max_length=120)
    cause:Literal["timeout","skip","pool","slow"]|None=None


def review_card(tid,r,previous=None):
    t=task(tid)
    report=t["report"]
    if not report or not report.get("order"):
        raise HTTPException(409,"缺少可审核的业务记录")
    if r.action=="withdraw" and previous is None:
        raise HTTPException(409,"缺少原版本")
    data=None
    if r.action!="withdraw":
        cause=r.cause or report["cause"]
        if cause in ("normal","unknown") or (r.action=="correct" and not r.cause):
            raise HTTPException(409,"请先人工确认根因")
        if re.search(r"HO\d+|\d{7,}|@",r.title,re.I):
            raise HTTPException(422,"卡片不得包含业务编号和个人信息")
        data=dict(cause=cause,title=r.title.strip() or d.LABELS[cause][0],symptom=report["symptom"],
                  path=report["path"],exclusions=d.LABELS[cause][2])
    try:
        return {"id":s.revise(tid,t["oid"],data,r.reviewer,previous)}
    except (sqlite3.IntegrityError,ValueError):
        raise HTTPException(409,"已审核或版本已失效，请刷新知识库")


@app.post("/api/diagnoses/{tid}/feedback")
def feedback(tid:int,r:Review):
    return review_card(tid,r)


@app.post("/api/knowledge/{n}/revisions")
def revise(n:int,r:Review):
    return review_card(one("SELECT task FROM cards WHERE id=?",(n,))["task"],r,n)


class Query(BaseModel):
    text:str=Field(min_length=1,max_length=256)


@app.post("/api/knowledge/search")
def search(q:Query):
    if not s.encoder:
        raise HTTPException(503,"知识索引不可用")
    return s.search(re.sub("HO[0-9]+","",q.text))


class Subscription(BaseModel):
    recipient:str=Field(pattern=r"^[A-Za-z0-9._-]{1,45}@example\.invalid$")
    enabled:bool=True


@app.post("/api/subscriptions")
def subscribe(sub:Subscription):
    change("INSERT OR REPLACE INTO subscriptions VALUES(?,?)",(sub.recipient,int(sub.enabled)))
    return sub


@app.get("/api/overview")
def overview():
    try:
        recent=d.orders(limit=60)
        healthy=True
    except Exception:
        recent=[]
        healthy=False
    return dict(orders=recent,db=healthy,vector=bool(s.encoder),model=d.MODEL if d.URL else "",
        topology=d.TOPO,tasks=rows("SELECT id,question,oid,created,status,incident FROM tasks ORDER BY id DESC LIMIT 35"),
        cards=rows("SELECT * FROM cards ORDER BY id DESC LIMIT 80"),
        subscriptions=rows("SELECT * FROM subscriptions"),
        incidents=[incident_data(i) for i in rows("SELECT * FROM incidents ORDER BY id DESC LIMIT 20")])


app.mount("/",StaticFiles(directory=os.getenv("WEB_DIR","/web"),html=True,check_dir=False),name="web")
