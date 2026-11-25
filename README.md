# WMS Business · 仓储业务服务

智能仓储系统的业务核心：管理商品与仓库资料，组织出入库及审核流程，维护准确的库存、冻结量与流水，为工作台和 Agent 提供统一的业务 API。

采用 **Java 21 + Spring Boot + JDBC**。本地开发可使用 H2，完整部署使用 MySQL 8.4；库存变更在事务内完成，审核重试与并发操作有一致性约束。

## 项目仓库

| 仓库 | 作用 |
| --- | --- |
| [wms-agent](https://github.com/x-tian-lab/wms-agent) | 项目总览、主管与四专家、对话查询、业务草稿方案 |
| **[wms-business](https://github.com/x-tian-lab/wms-business)** | 当前仓库：鉴权、单据、库存、主数据、完整部署入口 |
| [wms-web](https://github.com/x-tian-lab/wms-web) | Vue 仓储工作台、看板、审核界面与 Agent 聊天 |

## 运行截图

以下为连接本服务的工作台实际画面，数据为模拟业务数据。

### 单据与审核

![出入库单据、状态、业务筛选和审核操作](docs/images/documents.png)

### 库存与流水

![按商品、批次和库位展示库存及变动流水](docs/images/inventory.png)

## 业务能力

| 模块 | 功能 |
| --- | --- |
| 基础资料 | 供应商、客户、商品分类、商品、仓库、库区、库位；查询、编辑与 Excel 导入导出 |
| 出入库 | 采购入库、客户退货、销售出库、调拨出库、报废及其他业务子类型 |
| 库存作业 | 移库、带符号数量调整、实盘数量盘点、冻结与解冻 |
| 单据流转 | 草稿编辑、提交、审核、驳回；组合筛选、日期范围与分页 |
| 库存追溯 | 在库量、冻结量、可用量、批次与效期、库存流水 |
| 预警看板 | 安全库存上下限、临期预警、7 / 30 天库存趋势与待审核统计 |
| 用户权限 | 登录与退出、角色权限、菜单配置，权限撤销对已有登录即时生效 |

## 库存如何保持一致

业务单据先保存草稿，再提交审核；**只有审核通过才改变库存并记录流水**。

```mermaid
flowchart LR
    D[创建 / 编辑草稿] --> S[提交]
    S --> A{人工审核}
    A -->|通过| T[事务更新库存与流水]
    A -->|驳回| R[驳回状态]
    G[Agent 方案] --> C[用户确认]
    C --> D
```

- 审核幂等：重复审核不会重复扣减或增加库存。
- 草稿幂等：支持 `Idempotency-Key`，相同请求返回同一草稿，冲突内容被拒绝。
- 并发控制：单据与库存键加锁，库存键按固定顺序获取，校验可用库存。
- 冻结量不超过在库量；盘点数量表示实盘总量，调整数量表示带正负号的差额。
- 默认角色包括管理员、仓管、查看者和审核员；审核权限与建单权限可分别授予。

## 完整系统启动

准备 Git、Docker Engine / Docker Desktop、Docker Compose v2 和 Python 3。三个私有仓库需要当前 GitHub 账号具备读取权限。Docker 会构建前端、Java 和 Python 服务，宿主机无需安装 Maven 或 Node.js。

```bash
mkdir wms-stack
cd wms-stack
git clone https://github.com/x-tian-lab/wms-agent.git
git clone https://github.com/x-tian-lab/wms-business.git
git clone https://github.com/x-tian-lab/wms-web.git
cd wms-business/deployment
python init_env.py
docker compose up --build -d --wait
```

浏览器打开 **http://127.0.0.1:8090**。用户名为 `admin`，随机初始密码见 `wms-business/deployment/.env` 的 `ADMIN_PASSWORD`；配置文件只保留在本机。

首次使用可按以下顺序操作：

1. 在基础资料中创建仓库、库区、库位和商品。
2. 创建入库草稿，提交并审核。
3. 在库存页核对库存与流水，在看板查看变动趋势。
4. 打开“仓储 Agent”，询问“当前库存有哪些？”。

默认 Agent 为离线模式，无需模型密钥。在线模型设置见[Agent 仓库](https://github.com/x-tian-lab/wms-agent#快速体验)。

```bash
docker compose ps
docker compose logs --tail=100
docker compose stop
docker compose up -d --wait
```

MySQL 数据保存在命名卷中，停止与重启保留数据。页面仅绑定本机 `127.0.0.1:8090`，MySQL 与双后端通过容器网络通信；公网部署时再接入域名与 HTTPS 反向代理。

## 本地开发

需要 Java 21、Maven 3.9 和 Python 3（下面用于生成随机配置）。在本仓库目录执行：

```bash
export JWT_SECRET="$(python -c 'import secrets; print(secrets.token_urlsafe(40))')"
export ADMIN_PASSWORD="$(python -c 'import secrets; print(secrets.token_urlsafe(20))')"
mvn spring-boot:run
```

默认地址 `http://127.0.0.1:8080`，使用本地持久化 H2；初始管理员为 `admin`，密码为本次设置的 `ADMIN_PASSWORD`。请在启动前将密码保存在本机密码管理器中。Windows PowerShell 可用 `$env:JWT_SECRET=...` 和 `$env:ADMIN_PASSWORD=...` 设置对应变量。

| 环境变量 | 用途 |
| --- | --- |
| `JWT_SECRET` | 登录签名密钥，至少 32 字符 |
| `ADMIN_PASSWORD` | 首次创建管理员的密码，至少 12 字符 |
| `DB_URL` | 可选 JDBC 地址；不设置则使用本地 H2 |
| `DB_USER` / `DB_PASSWORD` | 数据库凭据 |
| `BIND_ADDRESS` | 绑定地址，开发默认本机，容器中为 `0.0.0.0` |

`.env.example` 提供变量示例；Maven 不会自动读取 `.env`，需要先将配置加载到进程环境。

## API 与测试

API 前缀 `/api`，覆盖登录、用户、角色、菜单、主数据、单据、库存、流水、预警和看板。`GET /api/health` 为健康探针；业务请求使用登录返回的 Bearer Token。

```bash
mvn test
mvn package
```

当前 22 项业务测试覆盖单据状态、事务、并发、库存与冻结、效期、权限、幂等及 Excel 回滚，已分别在 H2 和真实 MySQL 通过。CI 包含密钥扫描、回归与容器检查；完整 Compose 验收还检查入库审核、Agent 查询和重启后的数据保留。

[CI 运行记录](https://github.com/x-tian-lab/wms-business/actions) · [安全说明](SECURITY.md)
