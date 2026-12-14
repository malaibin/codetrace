# CodeTrace 纯 Java（JDK 21）测试服务器部署指南

面向无 Docker、无 Python、无 `make` 的纯 Java Linux 测试服务器，所有能力收口为 2 个 Spring Boot 3.5.7 Fat JAR（共 4 个进程），单库单账号连接公司测试 MySQL。

## 组件说明

- `codetrace-lab.jar`：分别以 `order`(18101)、`payment`(18102)、`ticket`(18103) 启动 3 个微服务进程，`ticket` 保持独立 4 连接 HikariCP 池以真实复现 F2 连接池耗尽。
- `codetrace-platform.jar`：单端口 `18080` 同时承载：
  - 诊断工作台前端与 API（`/`）
  - 靶场控制台（`/lab/`，内置「一键初始化演示样例」）
  - 模拟通知收件箱（`/mail/`，替代 Mailpit）
  - 内置轻量监控采集与规则告警引擎（替代 Prometheus + Alertmanager）
  - 本地中文向量检索（`bge-small-zh-v1.5` ONNX Runtime 1.16.3，兼容 CentOS 7 `glibc 2.17`，含纯 Java 词袋自动兜底）
  - DeepSeek 两段式辅助诊断（`model.plan` + `model.verify`）

## 服务器部署步骤

1. 上传并解压部署包：
   ```bash
   tar -xzf codetrace-jdk21-dist.tar.gz
   cd codetrace-jdk21
   ```
2. 编辑 `config/application.yml`，填入 DeepSeek `api-key`（也可在启动前 `export DEEPSEEK_API_KEY=sk-xxx`）：
   ```bash
   vim config/application.yml
   ```
3. 启动服务（如 JDK 21 不在默认 PATH，可传 `JAVA_BIN=/path/to/jdk21/bin/java`）：
   ```bash
   bash start.sh
   ```
4. 初始化演示样例（可选，也可直接在靶场页面点击「✨ 一键初始化演示样例」）：
   ```bash
   bash seed.sh
   ```
5. 访问地址：
   - 诊断工作台：`http://<服务器IP>:18080/`
   - 靶场控制台：`http://<服务器IP>:18080/lab/`
   - 通知收件箱：`http://<服务器IP>:18080/mail/`

## 常用运维命令

- 查看状态：`bash status.sh`
- 停止服务：`bash stop.sh`
- 查看日志：`tail -f logs/platform.out` / `tail -f logs/order.out`
- 调整端口：`PLATFORM_PORT=8080 bash start.sh`
