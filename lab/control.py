"""Loopback-only simulator. This process is separate from the diagnostic worker."""
import json
import os
import threading
import time
import uuid
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

import httpx
from fastapi import FastAPI, HTTPException, Request
from fastapi.responses import HTMLResponse, JSONResponse
from starlette.middleware.trustedhost import TrustedHostMiddleware

from releases import deploy, services

app = FastAPI(docs_url=None, redoc_url=None)
app.add_middleware(TrustedHostMiddleware, allowed_hosts=["localhost","127.0.0.1"])
client = httpx.Client(timeout=12, trust_env=False)
state = {"case":"NORMAL", "running":False, "samples":[], "errors":0}
guard = threading.Lock()
record_lock = threading.Lock()
stop = threading.Event()
history = Path(".run/samples.jsonl")
urls = {s: f"http://127.0.0.1:{18101+i}" for i,s in enumerate(services)}
if os.getenv("INTERNAL_DNS"):
    urls = {s:f"http://{s}:8080" for s in services}


@app.middleware("http")
async def local(req: Request, next):
    if req.method == "POST" and (req.headers.get("X-Lab") != "local" or
            req.headers.get("origin") not in [None, "http://127.0.0.1:18081","http://localhost:18081"]):
        return JSONResponse({"detail":"仅允许本地控制台操作"},403)
    return await next(req)


def send(url, channel="APP", delay=500):
    body = dict(id="HO"+str(time.time_ns()), trace=uuid.uuid4().hex, parent="root", channel=channel, delay=delay)
    response = client.post(url, json=body).raise_for_status()
    return {"id":body["id"], "channel":channel, "state":response.text, "trace":body["trace"]}


def buy(case, channel="APP"):
    sample = send(urls["order"]+"/buy", channel, 1800 if case=="X1" else 500)
    with record_lock, history.open("a", encoding="utf-8", newline="\n") as f:
        f.write(json.dumps(dict(sample, scenario=case))+"\n")
        state["samples"] = [sample] + state["samples"][:9]
    return sample


def load(case):
    def worker():
        while not stop.is_set():
            try:
                send(urls["ticket"]+"/availability")
            except httpx.HTTPError:
                state["errors"] += 1
                stop.wait(.2)

    def order():
        try:
            buy(case)
        except httpx.HTTPError:
            state["errors"] += 1

    try:
        with ThreadPoolExecutor(max_workers=24) as pool:
            for _ in range(4):
                pool.submit(worker)
            stop.wait(.35)
            for _ in range(360):
                if stop.is_set():
                    break
                pool.submit(order)
                stop.wait(.125)
            stop.set()
    finally:
        stop.set()
        state["running"] = False


def switch(name):
    if name=="K1" and state["case"] not in ("F1","K1"):
        raise HTTPException(409, "请先运行 F1")
    targets = deploy(name)
    for s in services:
        for _ in range(25):
            try:
                v = client.get(urls[s]+"/version",timeout=1).raise_for_status().json()
                if v["sha"] == targets[s]:
                    break
            except httpx.HTTPError:
                pass
            time.sleep(.1)
        else:
            raise HTTPException(503, s+" 版本尚未生效")
    state.update(case=name, samples=[], errors=0)


@app.get("/lab/status")
def status():
    return state


@app.post("/lab/scenarios/{case}")
def trigger(case:str):
    if case not in ("NORMAL","F1","F2","F3","K1","X1","CONTROL"):
        raise HTTPException(400, "未知场景")
    with guard:
        if state["running"]:
            raise HTTPException(409, "负载运行中，先复位")
        switch(case)
        if case in ("F2","CONTROL"):
            stop.clear()
            state.update(running=True)
            threading.Thread(target=load,args=(case,),daemon=True).start()
        else:
            buy(case)
            if case in ("NORMAL","F3"):
                buy(case,"WEB")
            if case in ("F1","K1","X1"):
                time.sleep(1)
        return state


@app.post("/lab/reset")
def reset():
    with guard:
        stop.set()
        for _ in range(120):
            if not state["running"]:
                break
            time.sleep(.1)
        if state["running"]:
            raise HTTPException(409, "等待在途请求结束")
        switch("NORMAL")
        return state


@app.get("/", response_class=HTMLResponse)
def home():
    return Path("lab/index.html").read_text(encoding="utf-8")
