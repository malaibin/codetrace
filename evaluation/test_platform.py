import json
import sys
import tempfile
import time
import unittest
from pathlib import Path
from unittest.mock import patch

sys.path.insert(0,str(Path(__file__).resolve().parents[1]/"platform"))
import store as s
import diagnose as d
import main
from fastapi.testclient import TestClient


class Tests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.folder=tempfile.TemporaryDirectory()
        s.DB=cls.folder.name+"/test.db"
        s.MODEL=Path(".cache/model")
        s.init()
        cls.client=TestClient(main.app)

    @classmethod
    def tearDownClass(cls):
        cls.folder.cleanup()

    def test_model_planning_and_validation(self):
        # Use only local logs and a protocol double. Neither a remote model nor credentials are needed.
        order={"oid":"HO123456789012","ts":10000,"channel":"APP","state":"ISSUE_UNKNOWN",
               "number":"***9372","payment":"SUCCESS","trace":"test-trace"}
        sha="a"*40
        path=Path(self.folder.name)/(sha+".json")
        path.write_text(json.dumps(dict(sha=sha,base="b"*40,diff="+        return 200;")))
        task=dict(id=2000,question="能再出一次吗",created=time.time(),oid=order["oid"],mode="ai")
        events=[dict(event=k,span="01",parent="01",sha=sha,instance="demo",ms=t,ts=t,detail="timeoutMs=200",
                     service="order" if i<2 else "ticket")
                for i,(k,t) in enumerate([("ISSUE_SENT",0),("READ_TIMEOUT",200),("ISSUE_RECEIVED",1),("TICKET_SAVED",500)])]
        with patch.object(d,"orders",return_value=[order]),patch.object(d,"trace_of",return_value=events), \
             patch.object(d,"sql",return_value=[{"n":1}]),patch.object(d,"VERSIONS",path.parent), \
             patch.object(d,"URL","http://model.invalid"),patch.object(d,"MODEL","protocol-test"), \
             patch.object(d,"model_request") as model:
            model.side_effect=[({"tools":["getCodeDiff","getDeployments"]},{}),({"cause":"timeout"},{})]
            r=d.investigate(task)
            self.assertEqual((r["mode"],r["cause"]),("protocol-test","timeout"))
            self.assertNotIn(order["oid"],str(model.call_args_list))
            model.side_effect=[({"tools":["writeTicket"]},{})]
            self.assertEqual(d.investigate(task)["mode"],"规则")
            model.side_effect=TimeoutError
            self.assertEqual(d.investigate(task)["cause"],"timeout")
            self.assertEqual(d.classify(order,events[:2],"",[],{}),"unknown")

    def test_knowledge(self):
        data=dict(title="出票超时",cause="timeout",symptom="支付成功无票号",path="getTrace",exclusions="未调用")
        old=s.revise(7,"first",data,"test")
        s.index()
        self.assertEqual(s.search("扣款无票号")[0]["id"],old)
        self.assertFalse(s.search("支付成功无票号","first"))
        new=s.revise(7,"first",dict(data,title="修订"),"test",old)
        self.assertFalse(s.search("扣款无票号"))
        s.index()
        self.assertEqual(s.search("扣款无票号")[0]["id"],new)
        with self.assertRaises(ValueError):
            s.revise(7,"first",None,"test",old)
        s.revise(7,"first",None,"test",new)
        self.assertFalse(s.search("扣款无票号"))

    def test_alerts(self):
        with patch.object(d,"related",return_value=[dict(order="demo")]):
            def send(name,service,status="firing"):
                main.alerts({"alerts":[dict(labels=dict(alertname=name,service=service,env="demo"),
                    startsAt="2026-01-02T01:02:03Z",status=status)]})
            for _ in range(3):
                send("TicketPoolStarved","ticket")
            send("OrderIssueFailures","order")
            self.assertEqual(len(s.rows("SELECT * FROM incidents")),1)
            self.assertEqual(len(s.rows("SELECT * FROM tasks WHERE incident IS NOT NULL")),1)
            send("OrderIssueFailures","order","resolved")
            self.assertEqual(main.get_incident(1)["status"],"active")
            send("TicketPoolStarved","ticket","resolved")
            self.assertEqual(main.get_incident(1)["status"],"recovered")
            self.assertFalse(main.get_incident(1)["reviewed"])

    def test_boundary(self):
        post=self.client.post
        self.assertEqual(post("/api/alerts/webhook",json={}).status_code,403)
        self.assertEqual(post("/api/subscriptions",json={"recipient":"test@external.invalid"}).status_code,422)
        self.assertEqual(post("/api/diagnoses",json={"question":"缺少订单号"}).status_code,422)
        self.assertEqual(post("/api/diagnoses",json={"question":"HO123456789012"},headers={"Origin":"https://example.org"}).status_code,403)
        self.assertEqual(post("/lab/reset",json={}).status_code,405)
