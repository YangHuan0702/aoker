/** A completed push stage from older clients is sufficient for the console handoff. */
export function ciHandoffReadiness(record: any): { ready: boolean; reason: string; commit: string } {
 const commit = record.commit || record.checksEvidence?.commit || '';
 const blocked = (reason: string) => ({ ready: false, reason, commit });
 const progress = Array.isArray(record.progress) ? record.progress : [];
 const push = progress.find((step: any) => step.id === 'gitee-push');
 if (push?.phase !== 'AI' || push.status !== 'SUCCESS') return blocked('尚未上报代码推送成功');
 if (!record.repositoryUrl?.trim() || !record.branch?.trim()) return blocked('已上报推送成功，但缺少仓库地址或分支');
 if (record.workflowPolicyVersion != null && record.workflowPolicyVersion !== 1) return blocked('工作流策略版本不受支持');
 const repositoryStage = record.buildType === 'maintenance' ? 'repository-inspect' : 'repository-create';
 const componentStages = ['frontend', 'backend'].includes(record.component) ? [`${record.component}-build`] : ['backend-build', 'frontend-build'];
 for (const id of ['requirements', repositoryStage, ...componentStages, 'checks', 'gitee-push']) {
  const step = progress.find((item: any) => item.id === id);
  if (step?.phase !== 'AI' || (step.status !== 'SUCCESS' && !(id.endsWith('-build') && step.status === 'SKIPPED'))) {
   return blocked(`已上报推送成功，尚未完成：${step?.title || id}`);
  }
 }
 const incomplete = progress.find((step: any) => step.phase === 'AI' && !['SUCCESS', 'SKIPPED'].includes(step.status));
 if (incomplete) return blocked(`已上报推送成功，尚未完成：${incomplete.title || incomplete.id}`);
 if (!record.todos?.length || record.todos.some((todo: any) => todo.status !== 'DONE')) return blocked('已上报推送成功，项目 TODO 尚未全部完成');
 if (!/^(?:[a-f0-9]{40}|[a-f0-9]{64})$/i.test(commit)) return blocked('已上报推送成功，但缺少完整提交 SHA');
 const evidence = record.checksEvidence;
 if (evidence?.commit !== commit || evidence.exitCode !== 0 || evidence.cleanWorktree !== true
  || !Array.isArray(evidence.command) || !evidence.command.length || !evidence.completedAt) {
  return blocked('已上报推送成功，但缺少与提交匹配的成功自检记录');
 }
 if (record.imageTag && !/^[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}$/.test(record.imageTag)) return blocked('镜像标签格式不正确');
 return { ready: true, reason: '代码推送与自检已完成，可由中台接管并执行 CI', commit };
}
