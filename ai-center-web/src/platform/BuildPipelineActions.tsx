import { useRef, useState } from 'react';
import { Button, Card, Space, Steps, Tooltip, Typography } from 'antd';
import { ciHandoffReadiness } from './pipelineReadiness';

type Stage = 'CI' | 'CD' | 'GATEWAY';
type Props = {
 record: any;
 disabled: boolean;
 onRun: (buildId: string, stage: Stage) => Promise<void>;
 compact?: boolean;
};
const stages: Stage[] = ['CI', 'CD', 'GATEWAY'];
const names = { CI: '执行 CI', CD: '执行 CD', GATEWAY: '发布网关' };

export default function BuildPipelineActions({ record, disabled, onRun, compact = false }: Props) {
 const [loading, setLoading] = useState<Stage>();
 const submitting = useRef(false);
 const status = record.status;
 const handoff = ciHandoffReadiness(record);
 const canHandoff = status === 'BUILDING' && !record.pipelineSubmittedAt && !record.ci && handoff.ready;
 const verifiedCi = /^[a-f0-9]{40}(?:[a-f0-9]{24})?$/i.test(record.commit || '')
  && record.ci?.status === 'SUCCESS'
  && record.ci?.verifiedCommit?.toLowerCase() === record.commit.toLowerCase();
 const healthyCd = verifiedCi && record.cd?.status === 'SUCCESS';
 const failed = ['FAILED', 'CI_FAILED', 'CD_FAILED', 'GATEWAY_FAILED'].includes(status);
 const retryStage: Stage | undefined = failed
  ? verifiedCi ? healthyCd ? 'GATEWAY' : 'CD' : record.ci ? 'CI' : undefined
  : undefined;
 const pendingStage: Stage | undefined = status === 'CI_PENDING' || canHandoff ? 'CI'
  : status === 'CD_QUEUED' && record.cd?.status !== 'QUEUED' ? 'CD' : status === 'GATEWAY_QUEUED' ? 'GATEWAY' : undefined;
 const activeStage: Stage | undefined = ['CI_QUEUED', 'CI_RUNNING'].includes(status) ? 'CI'
  : status === 'CD_RUNNING' || (status === 'CD_QUEUED' && record.cd?.status === 'QUEUED') ? 'CD' : undefined;
 const eligible = retryStage || pendingStage;
 const done = { CI: verifiedCi, CD: healthyCd, GATEWAY: status === 'PUBLISHED' };
 const reason = (stage: Stage) => {
  if (disabled) return '平台 API 未连接';
  if (done[stage]) return '该阶段已完成';
  if (activeStage === stage) return '中台正在执行，请等待状态更新';
  if (stage === 'CI' && canHandoff) return handoff.reason;
  if (eligible === stage) return retryStage ? '保留当前提交，从失败阶段重试' : '立即由中台执行，自动推进也会处理此阶段';
  if (stage === 'CI') return status === 'BUILDING' ? handoff.reason : '需先修复开发阶段并创建新构建';
  return stage === 'CD' ? '需先通过 CI 和提交核验' : '需先等待 Jenkins CD 任务成功';
 };
 const run = async (stage: Stage) => {
  if (submitting.current) return;
  submitting.current = true;
  setLoading(stage);
  try { await onRun(record.id, stage); }
  finally { submitting.current = false; setLoading(undefined); }
 };
 if (compact) {
  if (status === 'PUBLISHED') return <Typography.Text type="secondary">已发布</Typography.Text>;
  const stage = eligible || activeStage || 'CI';
  return <Tooltip title={failed && !retryStage ? '需先修复开发阶段并创建新构建' : reason(stage)}><span><Button size="small" type="primary" disabled={disabled || !eligible || !!loading} loading={!!loading} onClick={() => void run(stage)}>
   {activeStage ? stage === 'CI' ? 'CI 执行中' : record.cd?.status === 'QUEUED' ? 'CD 排队中' : 'CD 执行中' : retryStage ? `重试 ${stage === 'GATEWAY' ? '网关发布' : stage}` : names[stage]}
  </Button></span></Tooltip>;
 }
 return <Card size="small" title="中台发布操作">
  <Typography.Paragraph type="secondary">代码推送后由中台自动按顺序执行。也可在这里手动触发当前阶段；失败后从对应阶段重试。Agent 每隔几秒查询发布状态即可。</Typography.Paragraph>
  {status === 'BUILDING' && <Typography.Paragraph type={canHandoff ? 'success' : 'warning'}>
   {handoff.reason}{canHandoff && <> · 提交 <Typography.Text code>{handoff.commit}</Typography.Text></>}
  </Typography.Paragraph>}
  <Steps size="small" items={stages.map(stage => ({
   title: stage === 'CI' ? 'CI 构建与提交核验' : stage === 'CD' ? 'Jenkins CD 部署' : '网关发布',
   status: done[stage] ? 'finish' : retryStage === stage ? 'error' : activeStage === stage || pendingStage === stage ? 'process' : 'wait',
  }))}/>
  <Space wrap style={{ marginTop: 16 }}>
   {stages.map(stage => <Tooltip key={stage} title={reason(stage)}><span><Button
    type={eligible === stage ? 'primary' : 'default'}
    disabled={disabled || eligible !== stage || !!loading}
    loading={loading === stage}
    onClick={() => void run(stage)}
   >{done[stage] ? `${stage === 'GATEWAY' ? '网关' : stage} 已完成` : activeStage === stage ? `${stage} 执行中` : retryStage === stage ? `重试 ${stage === 'GATEWAY' ? '网关发布' : stage}` : names[stage]}</Button></span></Tooltip>)}
  </Space>
 </Card>;
}
