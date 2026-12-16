# MySQL 超时集成测试

`MySqlTimeoutIntegrationTest` 验证真实 MySQL 上的查询超时、取消与连接复用，因此**默认 `test` 不运行它**。需要显式运行专用任务，避免 CI 因环境变量缺失而静默跳过关键验证。

## 运行

在仓库根目录执行：

```sh
./scripts/test-mysql-timeout.sh --docker
```

该命令使用 Docker 启动临时 MySQL 8（数据库 `am`，账号 `am`/`am`），执行 `./gradlew mysqlTimeoutIntegrationTest`，结束后删除临时容器。需要本机 Docker 可访问镜像 `mysql:8.0`。

若已有 MySQL，可设置连接地址后直接运行 Gradle 任务：

```sh
export AIWATCH_TEST_MYSQL_URL='jdbc:mysql://127.0.0.1:3306/am?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=Asia/Shanghai'
cd server
./gradlew mysqlTimeoutIntegrationTest
```

数据库必须允许 `am` 用户连接，且该用户需能执行 `SELECT SLEEP(2)`、创建临时表等测试语句。任务要求 `AIWATCH_TEST_MYSQL_URL` 非空；未设置时会直接失败并提示本说明。

默认 `./gradlew test` 排除此集成测试；CI 或发布前验证必须显式运行上述任务或脚本。
