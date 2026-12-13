# CodeTrace

本地航空支付与出票故障演练系统。订单、支付、出票由独立 Spring Boot 服务处理。工作台核验 MySQL、日志、运行版本和监控证据，支持可选大模型、中文向量知识库和告警通知。

在当前项目根目录执行 `make demo-up`，然后打开[工作台](http://127.0.0.1:18080)和[独立靶场](http://127.0.0.1:18081)。新环境用 `make demo-seed` 生成样例。

- [运行、演示、模型配置与排障 SOP](docs/SOP.md)
- [本机验收记录](docs/verification.md)
- [部署配置](deploy/compose.yaml)与 [ARM64 本地镜像覆盖配置](deploy/local.yaml)

仅供本机模拟数据演练。外部模型默认关闭，测试邮件留在 [Mailpit](http://127.0.0.1:18025)。
