# WMS Business

独立实现，非原作者代码。Java 21 / Spring Boot 3.5.9 / JDBC，默认 H2 文件库；MySQL 8 可通过环境变量连接。这里用 JDBC 明确表达锁和事务，未采用课程介绍中的 MyBatis-Plus。

设置 `JWT_SECRET`（至少 32 字符）和 `ADMIN_PASSWORD`（至少 12 字符）后运行 `mvn spring-boot:run`。初始管理员名为 `admin`。`.env` 文件只是模板，Maven 启动前需把变量加载到环境，Docker Compose 会代为加载。

接口根路径 `/api`：登录、动态菜单、用户、主数据 CRUD / Excel、单据草稿 / 提交 / 审核 / 驳回、库存 / 流水 / 预警 / 看板。`GET /api/health` 为无鉴权探针。

单据类型 INBOUND、OUTBOUND、MOVE、ADJUST、COUNT、FREEZE、UNFREEZE。COUNT 的 quantity 表示实盘总量；ADJUST 为带符号差额。所有库存变化均在审核事务中生效；库存冻结量不能大于在库量，审核重试不会重复记账。

默认ADMIN可审核及管理系统；OPERATOR可维护主数据、建单与提交；VIEWER只读；AUDITOR能审核、不能建单。角色/权限/菜单可配置；每次请求读取当前权限，角色停用或权限撤销立即影响旧Token。Agent另要求agent.use，写工具仅创建草稿。

单据头关联warehouseId/partnerId/businessType。INBOUND支持PURCHASE/RETURN/OTHER；OUTBOUND支持SALE/TRANSFER/SCRAP/OTHER。采购关联供应商，销售与客户退货关联客户。省略businessType时兼容旧客户端的OTHER；仓库省略时从首行库位推导，并校验所有来源库位同仓。GET /api/documents/search支持组合筛选与分页，to日期包含全天。旧库会增加字段并回填能明确归属的单仓单据，不删除用户数据。

已知实现差异与未覆盖项见工作区的 `learning/status.json` 和 `learning/coverage.json`。开发与生产配置不可混用；不要把演示账号密码或 JWT secret 提交到仓库。

## Pre-release security verification

Known vulnerable dependency versions were updated after an OSV scan of the resolved Python, Maven and npm inventory. Recheck before deployment; a clean dependency scan is not a complete security assessment. Sensitive files are blocked by the local pre-commit hook and release packaging, and CI performs secret, regression and container checks. Container checks have to pass on the target runtime or CI before production deployment.
