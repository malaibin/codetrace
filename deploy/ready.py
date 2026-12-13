import time
import httpx

base="http://127.0.0.1:"
with httpx.Client(timeout=3,trust_env=False) as c:
    for _ in range(80):
        try:
            for port in [18101,18102,18103]:
                c.get(base+str(port)+"/version").raise_for_status()
                assert c.get(base+str(port)+"/actuator/health").json()["status"]=="UP"
            c.get(base+"18081/lab/status").raise_for_status()
            c.get(base+"18025/api/v1/messages").raise_for_status()
            c.get(base+"19090/-/ready").raise_for_status()
            c.get(base+"19093/-/ready").raise_for_status()
            c.get(base+"18080/").raise_for_status()
            info=c.get(base+"18080/api/overview").raise_for_status().json()
            assert info["db"] and info["vector"]
            print("工作台",base+"18080","控制台",base+"18081","邮箱",base+"18025","模型",info["model"] or "规则模式")
            break
        except (ValueError,AssertionError,httpx.HTTPError) as e:
            problem=repr(e)
            time.sleep(1)
    else:
        raise SystemExit("服务未就绪，请运行 make demo-logs。"+problem)
