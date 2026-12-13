"""Only the control side knows which cases are being exercised."""
import sys
import time
import json
from pathlib import Path
import httpx

client = httpx.Client(timeout=18,trust_env=False)
api = "http://127.0.0.1:18080/api/"
lab = "http://127.0.0.1:18081/lab/"


def get(path):
    return client.get(api+path).raise_for_status().json()


def post(path,body):
    return client.post(api+path,json=body).raise_for_status().json()


def scenario(case):
    path = "reset" if case=="reset" else "scenarios/"+case
    result = client.post(lab+path,headers={"X-Lab":"local"})
    if result.is_error:
        raise RuntimeError(result.text)
    return result.json()


def wait_for(action,seconds=65):
    end=time.monotonic()+seconds
    while time.monotonic()<end:
        value=action()
        if value:
            return value
        time.sleep(.35)
    raise TimeoutError("检查监控曲线、调查记录和容器状态")


def diagnose(oid,mode="full"):
    t=post("diagnoses",dict(question=f"订单 {oid} 已扣款，为什么没看到票号？",mode=mode))
    task=wait_for(lambda: (r if (r:=get("diagnoses/"+str(t["id"])))["report"] else None))
    report=task["report"]
    print(oid,t["id"],report["cause"],report["ms"],report["notes"],flush=True)
    return task


def seed(verify=True):
    samples=[]
    for case,expected in [("NORMAL","normal"),("F1","timeout"),("K1","timeout"),("F3","skip"),("X1","slow")]:
        sample=next(x for x in scenario(case)["samples"] if x["channel"]=="APP")
        print(case,flush=True)
        task=diagnose(sample["id"])
        r=task["report"]
        samples.append({"scenario":case,"oid":sample["id"],"diagnosis":task["id"],
                        "cause":r["cause"],"expected":expected,"elapsed":r["ms"]})
        Path(".run/seed.json").write_text(json.dumps(samples,indent=2), encoding="utf-8", newline="\n")
        if verify:
            assert r["cause"]==expected and r["evidence"], r["title"]
        if case=="F1" and r["cause"]==expected:
            # Simulates an explicit reviewer only for the known synthetic fixture.
            key=post(f'diagnoses/{task["id"]}/feedback',{"reviewer":"自动化模拟复核"})["id"]
            wait_for(lambda:any(c["id"]==key and c["state"]=="ready" for c in get("overview")["cards"]),15)
        if case=="K1" and verify:
            assert any(c["verdict"]=="路径已核验" for c in r["cards"])
        if case in ("F3","X1") and verify:
            assert all(c["verdict"]!="路径已核验" for c in r["cards"] if c["cause"]=="timeout")


def incident_test():
    previous={i["id"] for i in get("overview")["incidents"]}
    scenario("F2")
    def find():
        return next((i for i in get("overview")["incidents"] if i["id"] not in previous
                     and len(i["alerts"])>=2 and i["tasks"] and i["notices"]),None)
    item=wait_for(find,85)
    tid=item["tasks"][0]["id"]
    report=get("diagnoses/"+str(tid))["report"]
    print("F2",item["id"],tid,report["cause"],report["notes"],flush=True)
    assert report["cause"]=="pool",report["title"]
    assert len(item["tasks"])==1
    wait_for(lambda:not client.get(lab+"status").json()["running"],65)
    def recovered():
        item=get("incidents/"+str(original))
        if item["status"]=="recovered" and len([m for m in item["notices"] if m["status"]=="sent"])>=2:
            return item
    original=item["id"]
    result=wait_for(recovered,95)
    print("Recovered",result,flush=True)
    Path(".run/incident.json").write_text(json.dumps(result,ensure_ascii=False,indent=2), encoding="utf-8", newline="\n")


if __name__=="__main__":
    op=sys.argv[1]
    if op in ("seed","evaluate","incident"):
        try:
            if op!="incident":
                seed()
            if op!="seed":
                incident_test()
        finally:
            scenario("reset")
    else:
        print(json.dumps(scenario(op),ensure_ascii=False,indent=2))
