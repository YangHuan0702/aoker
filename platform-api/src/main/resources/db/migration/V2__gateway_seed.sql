INSERT INTO gateway_route(id,host,path,uri,route_order,auth,enabled,rate_limit,retries,circuit_breaker,status,owner) VALUES
('sales-weekly-report','sales-weekly-report.apps.example.internal','/**','http://sales-weekly-report.apps.svc:80',0,true,true,100,2,true,'PUBLISHED','hong.gildong'),
('hr-leave-board','hr-leave-board.apps.example.internal','/**','http://hr-leave-board.apps.svc:80',0,true,true,100,2,true,'PUBLISHED','kim.minji'),
('fab-yield-viewer','fab-yield-viewer.apps.example.internal','/**','http://fab-yield-viewer.apps.svc:80',0,true,true,80,1,true,'PUBLISHED','park.jisoo'),
('platform-console','ai-platform.example.internal','/**','http://platform-console.platform.svc:80',-10,true,true,200,1,true,'PUBLISHED','platform')
ON CONFLICT(id) DO NOTHING;
