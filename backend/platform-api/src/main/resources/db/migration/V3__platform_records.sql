CREATE TABLE IF NOT EXISTS platform_record (
  resource varchar(40) NOT NULL,
  id varchar(160) NOT NULL,
  payload jsonb NOT NULL,
  created_at timestamptz NOT NULL DEFAULT now(),
  updated_at timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY(resource, id),
  CHECK (resource IN ('apps','builds','approvals','users','skills','mcps','quotas','audit'))
);
CREATE INDEX IF NOT EXISTS idx_platform_record_resource_updated ON platform_record(resource, updated_at DESC);

INSERT INTO platform_record(resource,id,payload) VALUES
('apps','sales-weekly-report','{"id":"sales-weekly-report","name":"销售周报查询","owner":"hong.gildong","department":"销售运营","status":"RUNNING","version":12,"tier":"small","url":"https://sales-weekly-report.apps.example.internal"}'),
('apps','hr-leave-board','{"id":"hr-leave-board","name":"休假看板","owner":"kim.minji","department":"人力","status":"RUNNING","version":8,"tier":"small","url":"https://hr-leave-board.apps.example.internal"}'),
('apps','fab-yield-viewer','{"id":"fab-yield-viewer","name":"良率查看器","owner":"park.jisoo","department":"制造","status":"BUILDING","version":5,"tier":"medium","url":"https://fab-yield-viewer.apps.example.internal"}'),
('apps','it-asset-form','{"id":"it-asset-form","name":"资产登记表","owner":"lee.sungho","department":"IT","status":"RUNNING","version":3,"tier":"small","url":"https://it-asset-form.apps.example.internal"}'),
('apps','old-budget-tool','{"id":"old-budget-tool","name":"预算小工具","owner":"choi.yuna","department":"财务","status":"OFFLINE","version":2,"tier":"small","url":"https://old-budget-tool.apps.example.internal"}'),
('builds','build-128','{"id":"build-128","appId":"sales-weekly-report","appName":"销售周报查询","commit":"9f3c2ab","message":"feat: 新增周报筛选","source":"internal-app-builder v0.3","status":"SUCCESS","startedAt":"2026-12-04T09:12:00+08:00","durationSeconds":95,"stages":["配置校验","编译与测试","构建镜像","安全扫描","部署","网关路由"]}'),
('builds','build-127','{"id":"build-127","appId":"fab-yield-viewer","appName":"良率查看器","commit":"a12be34","message":"fix: 修复筛选条件","source":"internal-app-builder v0.3","status":"RUNNING","startedAt":"2026-12-04T09:18:00+08:00","durationSeconds":0,"stages":["配置校验","编译与测试","构建镜像","安全扫描","部署","网关路由"]}'),
('builds','build-126','{"id":"build-126","appId":"it-asset-form","appName":"资产登记表","commit":"7cd21ab","message":"feat: 登记表初版","source":"internal-app-builder v0.3","status":"FAILED","startedAt":"2026-12-03T16:41:00+08:00","durationSeconds":88,"failedStage":"构建镜像","failure":"依赖解析失败：spring-boot-starter-actuator"}'),
('approvals','approval-1','{"id":"approval-1","appId":"it-asset-form","department":"IT","type":"数据接口权限","description":"申请只读访问 hr-org-api","requester":"lee.sungho","risk":"LOW","status":"PENDING"}'),
('approvals','approval-2','{"id":"approval-2","appId":"fab-yield-viewer","department":"制造","type":"生产发布","description":"medium 档位，且声明了数据库写入","requester":"park.jisoo","risk":"MEDIUM","status":"PENDING"}'),
('approvals','approval-3','{"id":"approval-3","appId":"sales-weekly-report","department":"销售运营","type":"负责人变更","description":"hong.gildong → kim.dohyun（人员调动）","requester":"hong.gildong","risk":"LOW","status":"PENDING"}'),
('users','hong.gildong','{"id":"hong.gildong","name":"Hong Gil-dong","department":"销售运营","role":"USER","lastLogin":"今天 09:12","tokenEnabled":true}'),
('users','kim.minji','{"id":"kim.minji","name":"Kim Min-ji","department":"人力","role":"USER","lastLogin":"昨天 17:40","tokenEnabled":true}'),
('users','park.manager','{"id":"park.manager","name":"Park Min-su","department":"销售运营","role":"DEPT_ADMIN","lastLogin":"今天 08:55","tokenEnabled":true}'),
('users','admin.platform','{"id":"admin.platform","name":"Platform Admin","department":"平台组","role":"PLATFORM_ADMIN","lastLogin":"今天 09:30","tokenEnabled":true}'),
('users','lee.sungho','{"id":"lee.sungho","name":"Lee Sung-ho","department":"IT","role":"USER","lastLogin":"今天 10:02","tokenEnabled":true}'),
('users','choi.yuna','{"id":"choi.yuna","name":"Choi Yu-na","department":"财务","role":"USER","lastLogin":"3 周前","tokenEnabled":false}'),
('skills','internal-app-builder','{"id":"internal-app-builder","name":"内部应用构建","description":"构建业务小应用并发布到内部平台","version":"0.3","status":"PUBLISHED","owner":"platform-team","usageCount":128,"successRate":91,"mcpDependencies":["gitlab-internal","report-api"]}'),
('skills','data-access-guide','{"id":"data-access-guide","name":"内部数据接入","description":"指导应用通过 MCP 申请并读取内部数据","version":"0.1","status":"CANARY","owner":"data-platform","usageCount":41,"successRate":88,"mcpDependencies":["hr-org-api","mes-readonly"]}'),
('skills','report-page-kit','{"id":"report-page-kit","name":"报表页面套件","description":"生成带筛选与导出的报表页面","version":"0.2","status":"OFFLINE","owner":"platform-team","usageCount":0,"successRate":0,"mcpDependencies":[]}'),
('mcps','gitlab-internal','{"id":"gitlab-internal","name":"GitLab（内部）","type":"代码托管","url":"https://mcp.internal/gitlab","auth":"SSO 令牌","status":"HEALTHY","calls":1260,"latencyMs":120,"approvalRequired":false,"departments":["全部"],"tools":["create_repo","push_files","get_pipeline"]}'),
('mcps','report-api','{"id":"report-api","name":"平台上报接口","type":"平台服务","url":"https://mcp.internal/report","auth":"个人令牌","status":"HEALTHY","calls":3840,"latencyMs":35,"approvalRequired":false,"departments":["全部"],"tools":["report_step"]}'),
('mcps','hr-org-api','{"id":"hr-org-api","name":"组织架构（只读）","type":"内部数据","url":"https://mcp.internal/hr-org","auth":"SSO + 应用授权","status":"HEALTHY","calls":410,"latencyMs":85,"approvalRequired":true,"departments":["人力","IT"],"tools":["get_org_tree","find_employee"]}'),
('mcps','mes-readonly','{"id":"mes-readonly","name":"MES 生产数据（只读）","type":"内部数据","url":"https://mcp.internal/mes","auth":"SSO + 应用授权","status":"DEGRADED","calls":220,"latencyMs":640,"approvalRequired":true,"departments":["制造"],"tools":["query_yield","list_lots"]}'),
('mcps','doc-search','{"id":"doc-search","name":"内部文档检索","type":"知识库","url":"https://mcp.internal/docs","auth":"SSO 令牌","status":"OFFLINE","calls":0,"latencyMs":0,"approvalRequired":false,"departments":["全部"],"tools":["search_docs"]}'),
('quotas','销售运营','{"id":"销售运营","used":6,"total":10}'),
('quotas','制造','{"id":"制造","used":9,"total":10}'),
('quotas','人力','{"id":"人力","used":2,"total":8}'),
('quotas','财务','{"id":"财务","used":3,"total":8}'),
('quotas','IT','{"id":"IT","used":4,"total":10}'),
('quotas','采购','{"id":"采购","used":1,"total":6}')
ON CONFLICT(resource,id) DO NOTHING;
