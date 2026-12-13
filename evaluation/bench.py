"""Run only in a separate process. No business database is read or written."""
from concurrent.futures import ThreadPoolExecutor
from tempfile import TemporaryDirectory
from time import perf_counter
from statistics import median
import json
import store as s

cases=["支付成功订单未收到票号，调用方读取超时","出票服务连接池出现等待，事务内调用供应商",
       "支付后未发起出票，渠道判断跳过","出票响应耗时上升，订单状态未同步"]
def run():
    s.init()
    assert s.encoder
    encode=s.encode.__wrapped__
    s.encode=encode
    templates=[(cases[i%4]+f" 案例组{i}",) for i in range(128)]
    vectors=[encode(t[0]) for t in templates]
    def once(i):
        start=perf_counter()
        hit=s.search(cases[i%4]+f" 请求批次{i}")
        assert hit and all(x["state"]=="ready" for x in hit)
        return (perf_counter()-start)*1000
    prev=0
    for n in (1000,10000):
        with s.db(True,True) as c:
            for i in range(prev+1,n+1):
                c.execute("INSERT INTO cards(id,task,oid,title,state) VALUES(?,?,?,?,?)",
                          (i,i,str(i),templates[i%128][0],"withdrawn" if i%53==0 else "ready"))
                c.execute("INSERT INTO vectors(id,embedding,domain_id,env_id) VALUES(?,?,?,1)",
                          (i,vectors[i%128],2 if i%13==0 else 1))
        prev=n
        for level in [1,2]:
            with ThreadPoolExecutor(level) as p:
                list(p.map(once,range(20)))
                rounds=[sorted(p.map(once,range(200))) for _ in range(3)]
            print(json.dumps(dict(n=n, concurrency=level, p50_ms=round(median(r[99] for r in rounds),2),
                        p95_ms=round(median(r[189] for r in rounds),2), cache=False)),flush=True)

with TemporaryDirectory() as folder:
    s.DB=folder+"/bench.sqlite"
    run()
