import json
import os
import re
import time
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

import httpx
import pymysql
import yaml

import store

TOPO = yaml.safe_load(Path(__file__).with_name("topology.yml").read_text())
LOGS = Path(os.getenv("LOG_DIR", "/logs"))
VERSIONS = Path(os.getenv("RELEASE_DIR", "/evidence"))
PROM = os.getenv("PROM_URL","http://prom:9090")
pool = ThreadPoolExecutor(2)
MODEL = os.getenv("MODEL_NAME","")
URL = os.getenv("MODEL_URL","")
TOOLS = ["getTrace","getDeployments","getCodeDiff","queryMetrics","searchLogs"]
LABELS = {
    "timeout":("订单等待时间缩短，出票成功但未回写","核对已有票号，检查订单端读取超时配置并对账。","未发起请求、供应商变慢或未取得连接"),
    "slow":("出票处理变慢，订单等待超时","核查供应商耗时、票号与回写，核对存量订单。","调用方超时配置变化或未发起请求"),
    "skip":("渠道分支跳过自动出票","由订单团队核对渠道规则、支付流水及后续处理。","存在出票请求或票号"),
    "pool":("出票连接池争用，事务持有连接等待供应商","请出票团队核实事务边界和连接占用，核对受影响订单。","无连接等待或事务已在远程调用前结束"),
    "normal":("支付和出票记录一致","本次无需补偿。","票号不一致"),
    "unknown":("证据不足，需进一步核实","检查支付、出票方记录、完整链路和实际运行版本。","缺少现场证据")
}


def sql(query, params):
    conn = pymysql.connect(host=os.getenv("DB_HOST","mysql"),user="reader",password="local-reader",
                           charset="utf8mb4",cursorclass=pymysql.cursors.DictCursor,
                           connect_timeout=3,read_timeout=4,autocommit=True)
    try:
        with conn.cursor() as c:
            c.execute(query,params)
            return list(c.fetchall())
    finally:
        conn.close()


def orders(oid=None,limit=40):
    return sql("""SELECT o.oid,o.channel,o.state,o.masked,o.trace,o.ts,p.state AS payment,
        t.state AS ticket,t.masked AS number FROM lab_order.evidence o
        LEFT JOIN lab_payment.evidence p ON o.oid=p.oid
        LEFT JOIN lab_ticket.evidence t ON o.oid=t.oid """ +
        ("WHERE o.oid=%s " if oid else "")+"ORDER BY o.ts DESC LIMIT %s",
        (oid,limit) if oid else (limit,))


def logs(service, start, end, trace=None):
    out=[]
    for suffix in (".1",""):
        path=LOGS/(service+".jsonl"+suffix)
        if not path.is_file():
            continue
        with path.open() as f:
            for line in f:
                try:
                    r=json.loads(line)
                except json.JSONDecodeError:
                    continue
                if start<=r["ts"]<=end and (not trace or r["trace"]==trace):
                    out.append(r)
    return out


def trace_of(row):
    return sorted([r for s in TOPO for r in logs(s,row["ts"]-5000,row["ts"]+30000,row["trace"])
                   if r["order"]==row["oid"]],key=lambda r:r["ts"])


def related(start,end):
    ticket={r["trace"]:r for r in logs("ticket",start,end) if r["event"]=="CONNECTION_TIMEOUT"}
    return [r for r in logs("order",start,end) if r["event"]=="DOWNSTREAM_ERROR"
            and r["trace"] in ticket and ticket[r["trace"]]["parent"]==r["span"]]


def metrics(ts):
    out={}
    with httpx.Client(timeout=2,trust_env=False) as h:
        for key,expr in {"active":'hikaricp_connections_active{service="ticket"}',
                         "pending":'hikaricp_connections_pending{service="ticket"}',
                         "errors":'increase(ct_ticket_errors_total{service="order"}[30s])'}.items():
            response=h.get(PROM+"/api/v1/query_range",params={"query":expr,"start":ts-900,
                "end":min(ts+60,time.time()),"step":5}).raise_for_status().json()
            out[key]=[[int(t),round(float(v),2)] for series in response["data"]["result"]
                      for t,v in series["values"] if float(v)==float(v) and t>=ts-60]
    return out


def model_request(data, seconds):
    # No free-form user text, business identifiers, source code or raw logs leave the platform.
    headers={"Authorization":"Bearer "+os.getenv("MODEL_KEY","")}
    body={"model":MODEL,"temperature":0,"max_tokens":350,"messages":[
        {"role":"system","content":"你是航空工单诊断员。只返回 JSON。根据当前事实选择能区分原因的工具，或提交有依据的判断。不得提供操作命令。"},
        {"role":"user","content":store.dump(data)}]}
    # Both diagnostic steps need short JSON responses within the per-call deadline.
    if URL.startswith("https://api.deepseek.com/"):
        body["thinking"] = {"type":"disabled"}
        body["response_format"] = {"type":"json_object"}
    r=httpx.post(URL,json=body,headers=headers,timeout=seconds,trust_env=False).raise_for_status().json()
    return json.loads(r["choices"][0]["message"]["content"].strip().removeprefix("\x60\x60\x60json").strip("\x60\n ")), r.get("usage",{})


def classify(row, events, diff, peers, series):
    names={r["event"]:r for r in events}
    if row["payment"]!="SUCCESS":
        return "unknown"
    if row["state"]=="ISSUED" and row["number"] and row["number"]==row["masked"]:
        return "normal"
    if "CHANNEL_SKIPPED" in names and "ISSUE_SENT" not in names and not row["ticket"] and row["channel"]=="APP" and (
            "-        return channel" in diff and '+        return channel.equals("WEB");' in diff):
        return "skip"
    sent=names.get("ISSUE_SENT")
    received=names.get("ISSUE_RECEIVED")
    if not sent or not received or sent["span"]!=received["parent"]:
        return "unknown"
    if "READ_TIMEOUT" in names and "TICKET_SAVED" in names and row["number"]:
        saved=names["TICKET_SAVED"]
        if saved["ts"]<=names["READ_TIMEOUT"]["ts"]:
            return "unknown"
        if sent["detail"]=="timeoutMs=200" and "+        return 200;" in diff and saved["ms"]<1200:
            return "timeout"
        if sent["detail"]=="timeoutMs=1200" and saved["ms"]>1200 and diff=="":
            return "slow"
    if "CONNECTION_TIMEOUT" in names and "DOWNSTREAM_ERROR" in names and "+        return true;" in diff:
        held=any(r["event"]=="SUPPLIER_START" and r["detail"]=="transaction=true"
                 and r["sha"]==received["sha"] and 0<=received["ts"]-r["ts"]<3100 for r in peers)
        pending=any(v>0 and abs(t-row["ts"]/1000)<15 for t,v in series.get("pending",[]))
        if held and pending:
            return "pool"
    return "unknown"


def investigate(task):
    tid,oid=task["id"],task["oid"]
    deadline=task["created"]+60
    notes=[]
    evidence=[]
    used=[]
    usage=[]
    ai=bool(URL and MODEL and task["mode"]!="rules")
    if not ai:
        notes.append("规则模式 · 未启用外部模型")
    def run(name,fn,default=None):
        start=time.time()
        if start>=deadline-1:
            raise TimeoutError("调查超过时限")
        detail="完成"
        try:
            result=fn()
            if result is None or result==[]:
                detail="无记录"
            return result
        except Exception as err:
            detail="不可用 · "+type(err).__name__
            notes.append(name+" "+detail)
            return default
        finally:
            store.change("INSERT INTO steps(task,ts,tool,ms,detail) VALUES(?,?,?,?,?)",
                         (tid,start,name,round(1000*(time.time()-start)),detail))
            used.append(name)
    def add(source,text):
        evidence.append(dict(id="E%02d"%(len(evidence)+1),source=source,text=text))
    data=run("queryOrder",lambda:orders(oid),[])
    if not data:
        return dict(title="未找到可用记录",action="请核实订单号、数据源及权限。暂勿重复出票。",cause="unknown",
                    notes=notes, evidence=[],trace=[],cards=[],usage=[],mode="规则")
    row=data[0]
    add("MySQL · 业务视图",f'{row["channel"]} · 支付 {row["payment"] or "无记录"} · 订单 {row["state"]} · 出票侧 {row["number"] or "未见票号"}')
    symptom=("支付成功" if row["payment"]=="SUCCESS" else "支付待核实")+f' 订单{row["state"]} '
    if row["state"]!="ISSUED":
        symptom+="已扣款页面无票号 "
    symptom+=("出票方已出票" if row["number"] else "出票记录待核对")
    cards=[]
    if task["mode"]=="full":
        cards=run("searchKnowledge",lambda:pool.submit(store.search,symptom,oid).result(timeout=1),[])
    events=run("getTrace",lambda:trace_of(row),[])
    names={e["event"]:e for e in events}
    for event in events:
        if event["event"] in ("READ_TIMEOUT","ISSUE_SENT","TICKET_SAVED","CHANNEL_SKIPPED","CONNECTION_TIMEOUT","DOWNSTREAM_ERROR"):
            add("Trace · "+event["service"],f'{event["event"]} · {event["detail"]} · 当前调用 {event["ms"]} ms · {event["span"]}')
    is_pool="CONNECTION_TIMEOUT" in names or row["state"]=="ISSUE_FAILED"
    service="ticket" if is_pool else "order"
    possible=["getDeployments","getCodeDiff"] if row["state"]!="ISSUED" else []
    if is_pool:
        possible+=["searchLogs","queryMetrics"]
    if cards and cards[0]["score"]>=.65:
        priority=cards[0]["path"].split(",")
        possible.sort(key=lambda t: priority.index(t) if t in priority else 100)
    question=task["question"]
    focus="影响范围" if re.search("多少|几笔|影响|范围",question) else (
          "重复出票风险" if re.search("再出|补出|重复|重新出",question) else "原因定位")
    facts={"focus":focus,"payment":row["payment"],"state":row["state"],"ticket":bool(row["number"]),
           "events":[[e["event"],e["ms"]] for e in events][:18],"channel":row["channel"]}
    if cards:
        facts["references"]=[{"check":[t for t in c["path"].split(",") if t in TOOLS],
                              "exclude":c["exclusions"]} for c in cards if c["score"]>=.65]
    if ai and possible:
        plan=run("model.plan",lambda:model_request(dict(facts,allowed=possible,
                request='排列最有辨别力的取证顺序，格式 {"tools":["工具名"]}'),min(6,deadline-time.time()-1)))
        if plan and isinstance(plan[0],dict) and isinstance(plan[0].get("tools"),list) and all(
                n in possible for n in plan[0]["tools"]):
            usage.append(plan[1])
            possible=list(dict.fromkeys(plan[0]["tools"]+possible))
        else:
            ai=False
            notes.append("计划无效或模型不可用，继续规则查证")
    if "getCodeDiff" in possible and possible.index("getCodeDiff")<possible.index("getDeployments"):
        possible.remove("getDeployments")
        possible.insert(possible.index("getCodeDiff"),"getDeployments")
    diff=None
    deployment={}
    series={}
    peers=[]
    for tool in possible:
        if time.time()>deadline-10:
            notes.append("剩余时间不足，停止扩展调查")
            break
        if tool=="getDeployments":
            def deployed():
                revisions={(r["sha"],r["instance"]) for r in events if r["service"]==service
                           and re.fullmatch("[a-f0-9]{40}",r["sha"])}
                if len(revisions)!=1:
                    raise ValueError("无法唯一核对运行版本")
                sha,instance=revisions.pop()
                obj=json.loads((VERSIONS/(sha+".json")).read_text())
                if obj["sha"]!=sha:
                    raise ValueError("版本不符")
                return dict(obj,service=service,instance=instance)
            deployment=run(tool,deployed,{})
            if deployment:
                add("运行版本",f'{service} · {deployment["instance"]} · {deployment["base"][:9]} → {deployment["sha"][:9]}')
        elif tool=="getCodeDiff" and deployment:
            diff=run(tool,lambda:deployment["diff"])
            add("Policy.java",diff or "基线版本，未发现策略变更")
        elif tool=="searchLogs":
            peers=run(tool,lambda:logs("ticket",row["ts"]-4000,row["ts"]+4500),[])
            held=[e for e in peers if e["event"]=="SUPPLIER_START" and e["detail"]=="transaction=true"]
            if held:
                add("出票日志",f'附近 {len(held)} 次供应商等待发生在事务内，样例 Span {held[0]["span"]}')
        elif tool=="queryMetrics":
            series=run(tool,lambda:metrics(row["ts"]/1000),{})
            if series.get("pending"):
                add("Prometheus",f'连接等待峰值 {max(x[1] for x in series["pending"])} · 活跃连接峰值 {max((x[1] for x in series["active"]),default=0)}')
    cause=classify(row,events,diff,peers,series)
    title,action,exclusions=LABELS[cause]
    for card in cards:
        card["verdict"]="路径已核验" if card["cause"]==cause and cause!="unknown" and card["score"]>=.65 else "当前证据不支持沿用"
    impact=run("impact",lambda:sql("""SELECT count(DISTINCT oid) n FROM lab_order.evidence
               WHERE ts BETWEEN %s AND %s AND state=%s""",(row["ts"]-60000,row["ts"]+60000,row["state"]))[0]["n"])
    if impact is not None:
        add("同状态订单",f'前后各 60 秒内已产生 {impact} 笔，按订单去重，同状态不代表同一根因')
        if focus=="影响范围":
            action=f"前后各 60 秒内共 {impact} 笔同状态订单，需逐笔确认原因。"+action
    if ai:
        summary=run("model.verify",lambda:model_request(dict(facts, version_changed=bool(diff),
              transaction_wait=any(r["detail"]=="transaction=true" for r in peers),
              candidates={k:v[0] for k,v in LABELS.items()}, request='按现场证据独立选择最可能原因，格式 {"cause":"候选键"}'),
              min(7,deadline-time.time()-1)))
        if summary and isinstance(summary[0],dict) and summary[0].get("cause") in LABELS:
            usage.append(summary[1])
            if summary[0]["cause"]!=cause:
                notes.append("模型候选与证据校验结果有分歧，请人工复核。模型候选为"+LABELS[summary[0]["cause"]][0])
        else:
            ai=False
            notes.append("模型不可用或响应无效，展示规则结果")
    return dict(title=title,cause=cause,action="请勿直接重复出票。"+action,exclusions=exclusions,
                symptom=symptom,owner=TOPO[service]["owner"],service=service,notes=notes,order=row,
                trace=events,evidence=evidence,metrics=series,release=deployment,
                cards=cards,usage=usage,mode=MODEL if ai else "规则",path=",".join(n for n in used if n in TOOLS))
