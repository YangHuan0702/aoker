import { useEffect, useState, type ReactNode } from 'react';
import { Alert, Popconfirm, Button, Card, Empty, Form, Input, Modal, Select, Space, Statistic, Table, Tag, Typography, message } from 'antd';
import { CheckCircleOutlined, ExperimentOutlined, FileSearchOutlined, PlusOutlined, RobotOutlined, ToolOutlined } from '@ant-design/icons';

const { Title, Text, Paragraph } = Typography;
type Row = Record<string, any> & { id: string };
const titles: Record<string, [string, string]> = {
  models: ['模型服务', '统一接入模型供应商，管理模型能力并验证在线推理'],
  aiapps: ['AI 应用', '配置 Prompt、模型、知识库和工具，在发布前在线调试'],
  knowledge: ['知识库', '导入文档、生成向量索引，并验证检索结果'],
  tools: ['工具中心', '登记受控 HTTP 工具，配置运行权限并测试调用'],
  evals: ['评测与观测', '运行 Prompt 回归评测，追踪调用成本、延迟和质量'],
  traces: ['调用记录', '查看模型调用结果、延迟和 token 用量'],
  mcp: ['MCP 管理', '登记受控 MCP 服务，发现工具并验证 JSON-RPC 调用'],
};
const resourceFor: Record<string, string> = { models: 'models', aiapps: 'aiapps', knowledge: 'knowledge', tools: 'tools', evals: 'evals', traces: 'traces', mcp: 'mcps' };

async function jsonRequest(url: string, init?: RequestInit) {
  const response = await fetch(url, { ...init, headers: { 'Content-Type': 'application/json', ...(init?.headers || {}) } });
  const data = await response.json().catch(() => ({}));
  if (!response.ok) throw new Error(data.message || data.error || `请求失败 (${response.status})`);
  return data;
}

async function streamChat(app: Row, content: string, history: Array<{ role: string; content: string }>, onText: (text: string) => void, onSources: (sources: Row[]) => void) {
  const response = await fetch(`/api/ai/apps/${encodeURIComponent(app.id)}/chat/stream`, {
    method: 'POST', headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ message: content, messages: history }),
  });
  if (!response.ok || !response.body) throw new Error((await response.json().catch(() => ({}))).message || `请求失败 (${response.status})`);
  const reader = response.body.getReader(), decoder = new TextDecoder();
  let buffer = '', full = '';
  while (true) {
    const { value, done } = await reader.read();
    if (done) break;
    buffer += decoder.decode(value, { stream: true });
    const events = buffer.split('\n\n'); buffer = events.pop() || '';
    for (const event of events) for (const line of event.split('\n')) {
      if (!line.startsWith('data: ') || line === 'data: [DONE]') continue;
      const payload = JSON.parse(line.slice(6));
      if (payload.message) throw new Error(payload.message);
      if (payload.knowledgeSources) onSources(payload.knowledgeSources);
      const delta = payload.choices?.[0]?.delta?.content || '';
      full += delta; if (delta) onText(full);
    }
  }
  return full;
}

export default function AIWorkspace({ page }: { page: string }) {
  const [rows, setRows] = useState<Record<string, Row[]>>({});
  const [busy, setBusy] = useState(false);
  const [modal, setModal] = useState(false);
  const [editingApp, setEditingApp] = useState<Row>();
  const [editingRecord, setEditingRecord] = useState<Row>();
  const [versionApp, setVersionApp] = useState<Row>();
  const [appHistory, setAppHistory] = useState<Row[]>([]);
  const [form] = Form.useForm();
  const [toast, context] = message.useMessage();
  const [chatApp, setChatApp] = useState<Row>();
  const [prompt, setPrompt] = useState('请用三句话介绍这个 AI 中台。');
  const [answer, setAnswer] = useState('');
  const [streamSources, setStreamSources] = useState<Row[]>([]);
  const [chatHistory, setChatHistory] = useState<Array<{ role: string; content: string }>>([]);
  const [chatBusy, setChatBusy] = useState(false);
  const [knowledgeId, setKnowledgeId] = useState('');
  const [docTitle, setDocTitle] = useState('');
  const [docText, setDocText] = useState('');
  const [query, setQuery] = useState('');
  const [matches, setMatches] = useState<Row[]>([]);
  const [toolPayload, setToolPayload] = useState('{\n  "query": "hello"\n}');
  const [costPeriod, setCostPeriod] = useState<'today' | 'all'>('today');
  const [toolResult, setToolResult] = useState('');
  const [mcpTools, setMcpTools] = useState<Record<string, Row[]>>({});
  const [mcpResult, setMcpResult] = useState('');
  const [evalPrompt, setEvalPrompt] = useState('回答是否清晰、准确且没有编造？');
  const [evalInput, setEvalInput] = useState('我们如何接入 AI 中台？');
  const [evalJudgeId, setEvalJudgeId] = useState('');

  const refresh = async () => {
    setBusy(true);
    try {
      const names = ({
        aiapps: ['aiapps','models','knowledge','tools','mcps'],
        tools: ['tools','tool_approvals'],
        knowledge: ['knowledge','models','documents'],
        evals: ['evals','aiapps','models'],
      } as Record<string,string[]>)[page] || (page === 'mcp' ? ['mcps'] : [page]);
      const pairs = await Promise.all(names.map(async name => [name, await jsonRequest(`/api/platform/${name}`)] as const));
      setRows(Object.fromEntries(pairs));
    } catch (e) { toast.error(e instanceof Error ? e.message : '读取 AI 平台数据失败'); }
    finally { setBusy(false); }
  };
  useEffect(() => { void refresh(); }, []);
  const models = rows.models || [];
  const chatModels = models.filter(x => (x.modelType || 'chat') === 'chat');
  const embeddingModels = models.filter(x => x.modelType === 'embedding');
  const apps = rows.aiapps || [];
  const knowledge = rows.knowledge || [];
  const documents = rows.documents || [];
  const tools = rows.tools || [];
  const traces = rows.traces || [];
  const visibleTraces = costPeriod === 'today' ? traces.filter(t => String(t.createdAt || '').slice(0, 10) === new Date().toISOString().slice(0, 10)) : traces;
  const evaluations = rows.evals || [];
  const [evalAppId, setEvalAppId] = useState<string>();
  const [issued, setIssued] = useState<{id:string; key:string}>();
  const rotateKey = async (app: Row) => {
    try {
      const result = await jsonRequest(`/api/platform/aiapps/${encodeURIComponent(app.id)}/api-key`, { method: 'POST' });
      setIssued({ id: app.id, key: result.key });
      await refresh();
    } catch (e) { toast.error(e instanceof Error ? e.message : '生成密钥失败'); }
  };
  const selectedKnowledge = knowledge.find(x => x.id === knowledgeId) || knowledge[0];
  const title = titles[page] || titles.aiapps;

  const create = async (values: Row) => {
    const resource = resourceFor[page];
    const id = String(values.id || values.name || '').trim();
    const normalized = { ...values };
    if (page === 'aiapps') {
      normalized.knowledgeIds = Array.isArray(values.knowledgeIds) ? values.knowledgeIds : String(values.knowledgeIds || '').split(',').map((x: string) => x.trim()).filter(Boolean);
      normalized.toolIds = Array.isArray(values.toolIds) ? values.toolIds : [];
      normalized.mcpIds = Array.isArray(values.mcpIds) ? values.mcpIds : [];
    }
    if (page === 'tools') {
      try { normalized.parameters = values.parameters ? JSON.parse(values.parameters) : { type: 'object', properties: {} }; }
      catch { throw new Error('工具参数 Schema 必须是合法 JSON'); }
    }
    const data: Row = { ...normalized, id, status: values.status || (page === 'models' ? 'HEALTHY' : page === 'tools' || page === 'mcp' ? 'OFFLINE' : 'DRAFT'), createdAt: new Date().toISOString(), ...(page === 'aiapps' ? { promptVersion: 1 } : {}) };
    await jsonRequest(`/api/platform/${resource}`, { method: 'POST', body: JSON.stringify(data) });
    toast.success('已保存'); setModal(false); form.resetFields(); await refresh();
  };
  const saveApp = async () => {
    const values = await form.validateFields();
    if (!editingApp) return create(values);
    const knowledgeIds = Array.isArray(values.knowledgeIds) ? values.knowledgeIds : String(values.knowledgeIds || '').split(',').map((x: string) => x.trim()).filter(Boolean);
    const changed = values.systemPrompt !== editingApp.systemPrompt || values.modelId !== editingApp.modelId
      || JSON.stringify(knowledgeIds) !== JSON.stringify(editingApp.knowledgeIds || [])
      || JSON.stringify(values.toolIds || []) !== JSON.stringify(editingApp.toolIds || []);
    const updated = { ...values, knowledgeIds, toolIds: values.toolIds || [], mcpIds: values.mcpIds || [], updatedAt: new Date().toISOString() };
    await jsonRequest(`/api/platform/aiapps/${encodeURIComponent(editingApp.id)}`, { method: 'PATCH', body: JSON.stringify(updated) });
    toast.success(changed ? '配置已保存并生成 Prompt 新版本' : '应用信息已保存'); setEditingApp(undefined); setModal(false); form.resetFields(); await refresh();
  };
  const saveRecord = async () => {
    const values = await form.validateFields();
    if (editingRecord) {
      let patch: Row = { ...values };
      if (page === 'tools') {
        try { patch.parameters = values.parameters ? JSON.parse(values.parameters) : { type: 'object', properties: {} }; }
        catch { throw new Error('工具参数 Schema 必须是合法 JSON'); }
      }
      if (page === 'aiapps') patch = { ...patch, knowledgeIds: Array.isArray(values.knowledgeIds) ? values.knowledgeIds : [], toolIds: Array.isArray(values.toolIds) ? values.toolIds : [], mcpIds: values.mcpIds || [] };
      await jsonRequest(`/api/platform/${resourceFor[page]}/${encodeURIComponent(editingRecord.id)}`, { method: 'PATCH', body: JSON.stringify(patch) });
      toast.success('配置已更新'); setModal(false); setEditingRecord(undefined); form.resetFields(); await refresh(); return;
    }
    return create(values);
  };
  const restorePromptVersion = async (version: Row) => {
    if (!versionApp) return;
    const data = { modelId: version.modelId, systemPrompt: version.systemPrompt, knowledgeIds: version.knowledgeIds || [], toolIds: version.toolIds || [], mcpIds: version.mcpIds || [], restoredFrom: String(version.version) };
    try {
      await jsonRequest(`/api/platform/aiapps/${encodeURIComponent(versionApp.id)}`, { method: 'PATCH', body: JSON.stringify(data) });
      toast.success('已恢复配置并生成新版本'); setVersionApp(undefined); await refresh();
    } catch (e) { toast.error(e instanceof Error ? e.message : '恢复失败'); }
  };
  const deleteRecord = async (resource: string, row: Row) => {
    try { await jsonRequest(`/api/platform/${resource}/${encodeURIComponent(row.id)}`, { method: 'DELETE' }); toast.success('已删除'); await refresh(); }
    catch (e) { toast.error(e instanceof Error ? e.message : '删除失败'); }
  };
  const chat = async (app: Row, content: string, history: Array<{ role: string; content: string }> = chatHistory) => {
    if (!app.modelId) throw new Error('请在 AI 应用配置中选择 chat 模型');
    const result = await jsonRequest(`/api/ai/apps/${encodeURIComponent(app.id)}/chat`, { method: 'POST', body: JSON.stringify({ message: content, messages: history }) });
    return { text: result.choices?.[0]?.message?.content || '', usage: result.usage || {}, knowledgeSources: result.knowledgeSources || [] };
  };
  const runChat = async () => {
    if (!chatApp) { toast.warning('请先选择一个 AI 应用'); return; }
    setChatBusy(true); setAnswer(''); setStreamSources([]);
    try {
      let result: string;
      if ((chatApp.toolIds || []).length || (chatApp.mcpIds || []).length) {
        const response = await chat(chatApp, prompt);
        result = response.text || '模型没有返回文本';
        setStreamSources(response.knowledgeSources);
        setAnswer(result);
      } else {
        result = await streamChat(chatApp, prompt, chatHistory, setAnswer, setStreamSources) || '模型没有返回文本';
        setAnswer(result);
      }
      setChatHistory(current => [...current.slice(-38), { role: 'user', content: prompt }, { role: 'assistant', content: result }]); await refresh();
    }
    catch (e) { toast.error(e instanceof Error ? e.message : '调用失败'); }
    finally { setChatBusy(false); }
  };
  const ingest = async () => {
    if (!selectedKnowledge || !docText.trim()) return;
    try {
      await jsonRequest(`/api/ai/knowledge/${encodeURIComponent(selectedKnowledge.id)}/documents`, { method: 'POST', body: JSON.stringify({ title: docTitle || '未命名文档', content: docText, embeddingModelId: selectedKnowledge.embeddingModelId || embeddingModels[0]?.id }) });
      toast.success('文档已完成向量化并入库'); setDocText(''); setDocTitle(''); await refresh();
    } catch (e) { toast.error(e instanceof Error ? e.message : '文档导入失败'); }
  };
  const search = async () => {
    if (!selectedKnowledge || !query.trim()) return;
    try { const result = await jsonRequest(`/api/ai/knowledge/${encodeURIComponent(selectedKnowledge.id)}/search`, { method: 'POST', body: JSON.stringify({ query, embeddingModelId: selectedKnowledge.embeddingModelId || embeddingModels[0]?.id }) }); setMatches(result.results || []); }
    catch (e) { toast.error(e instanceof Error ? e.message : '检索失败'); }
  };
  const invokeTool = async (id: string) => {
    try { const result = await jsonRequest(`/api/ai/tools/${encodeURIComponent(id)}/invoke`, { method: 'POST', body: toolPayload }); setToolResult(JSON.stringify(result, null, 2)); }
    catch (e) { toast.error(e instanceof Error ? e.message : '工具调用失败'); }
  };
  const discoverMcp = async (id: string) => {
    try { const result = await jsonRequest(`/api/ai/mcps/${encodeURIComponent(id)}/tools/list`, { method: 'POST', body: '{}' }); setMcpTools(current => ({ ...current, [id]: result.tools || [] })); }
    catch (e) { toast.error(e instanceof Error ? e.message : 'MCP 工具发现失败'); }
  };
  const invokeMcp = async (id: string, name: string) => {
    try { const args = JSON.parse(toolPayload); const result = await jsonRequest(`/api/ai/mcps/${encodeURIComponent(id)}/tools/call`, { method: 'POST', body: JSON.stringify({ name, arguments: args }) }); setMcpResult(result.status === 'PENDING_APPROVAL' ? `已提交审批：${result.approvalId}` : JSON.stringify(result, null, 2)); }
    catch (e) { toast.error(e instanceof Error ? e.message : 'MCP 调用失败'); }
  };
  const runEval = async () => {
    const app = apps.find(a => a.id === evalAppId); if (!app) { toast.warning('请先选择评测应用'); return; }
    setChatBusy(true);
    try {
      const cases = evalInput.split('\n').map(x => x.trim()).filter(Boolean);
      if (cases.length > 50) throw new Error('每批最多 50 条，请拆分后运行');
      if (!cases.length) throw new Error('至少输入一个样例，每行一条');
      if (!evalJudgeId && !chatModels[0]?.id) throw new Error('请先配置可用的聊天模型，或选择评分模型');
      for (let i = 0; i < cases.length; i++) {
        const result = await chat(app, cases[i], []).catch(e => ({text:'', error: e instanceof Error ? e.message : '调用失败'}));
        let automatic: Record<string, any> = {};
        if (!('error' in result) && result.text) {
          try { automatic = await jsonRequest('/api/ai/evals/score', { method:'POST', body:JSON.stringify({modelId:evalJudgeId || chatModels[0]?.id,criterion:evalPrompt,input:cases[i],output:result.text}) }); }
          catch (e) { automatic = { judgeError:e instanceof Error?e.message:'自动评分失败' }; }
        }
        const evaluation = { id: `eval-${Date.now()}-${i}`, name: evalPrompt.slice(0, 64), appId: app.id, judgeModelId: evalJudgeId || chatModels[0]?.id, input: cases[i], promptVersion: app.promptVersion, output: 'error' in result ? result.error : result.text, status: result.text ? 'SUCCESS' : 'FAILED', autoScore: automatic.score ?? null, autoReason: automatic.reason ?? automatic.judgeError ?? null, reviewScore: null, createdAt: new Date().toISOString() };
        await jsonRequest('/api/platform/evals', { method: 'POST', body: JSON.stringify(evaluation) });
      }
      toast.success(`已运行并保存 ${cases.length} 条评测样例`); await refresh();
    } catch (e) { toast.error(e instanceof Error ? e.message : '评测失败'); }
    finally { setChatBusy(false); }
  };
  const openPromptHistory = async (app: Row) => {
    try {
      const versions: Row[] = await jsonRequest(`/api/platform/prompt_versions?appId=${encodeURIComponent(app.id)}`);
      setAppHistory(versions.sort((a,b) => Number(b.version)-Number(a.version)));
      setVersionApp(app);
    } catch { toast.error('读取历史版本失败'); }
  };
  const testModel = async (model: Row) => {
    try { const result = await jsonRequest(`/api/ai/models/${encodeURIComponent(model.id)}/test`, { method: 'POST' }); toast.success(`连通成功，${result.latencyMs} ms`); await refresh(); }
    catch (e) { toast.error(e instanceof Error ? e.message : '测试失败'); }
  };

  const heading = <div className="page-heading"><div><Title level={3}>{title[0]}</Title><Text type="secondary">{title[1]}</Text></div><Space><Button onClick={() => void refresh()} loading={busy}>刷新</Button>{['models', 'aiapps', 'knowledge', 'tools', 'mcp'].includes(page) && <Button type="primary" icon={<PlusOutlined />} onClick={() => { form.resetFields(); setModal(true); }}>{page === 'models' ? '接入模型' : page === 'aiapps' ? '创建 AI 应用' : page === 'knowledge' ? '新建知识库' : page === 'mcp' ? '登记 MCP 服务' : '登记工具'}</Button>}</Space></div>;

  let body: ReactNode;
  if (page === 'models') body = <>
    <Alert type="info" showIcon message="凭据安全" description="模型密钥只从 platform-api 进程环境变量读取。模型记录仅保存环境变量名，例如 OPENAI_API_KEY，不会保存密钥值。" />
    <div className="stats ai-stats"><Card><Statistic title="模型总数" value={models.length} /></Card><Card><Statistic title="可用模型" value={models.filter(x => x.status === 'HEALTHY').length} /></Card><Card><Statistic title="对话模型" value={chatModels.length} /></Card><Card><Statistic title="向量模型" value={embeddingModels.length} /></Card></div>
    <Table rowKey="id" loading={busy} dataSource={models} pagination={{ pageSize: 8 }} columns={[{ title: '模型', dataIndex: 'name', render: (v, r) => <><b>{v}</b><Text className="block" type="secondary">{r.id}</Text></> }, { title: '供应商', dataIndex: 'provider' }, { title: '模型标识', dataIndex: 'modelName', render: v => <Text code>{v}</Text> }, { title: '能力', dataIndex: 'modelType', render: v => <Tag>{v === 'embedding' ? '向量化' : '对话'}</Tag> }, { title: 'API 地址', dataIndex: 'baseUrl' }, { title: '密钥引用', dataIndex: 'secretEnv', render: v => v ? <Text code>{v}</Text> : '无' }, { title: '状态', dataIndex: 'status', render: v => <Tag color={v === 'HEALTHY' ? 'green' : 'default'}>{v}</Tag> }, { title: '操作', render: (_, row) => <Space><Button size="small" onClick={() => void testModel(row)}>连通测试</Button><Button size="small" onClick={() => { setEditingRecord(row); form.setFieldsValue(row); setModal(true); }}>编辑</Button></Space> }]} />
  </>;
  if (page === 'aiapps') body = <>
    <div className="ai-app-grid">{apps.map(app => <Card key={app.id} className="ai-app-card" title={<Space><RobotOutlined />{app.name}</Space>} extra={<Tag color={app.status === 'PUBLISHED' ? 'green' : 'blue'}>{app.status}</Tag>}><Text type="secondary">{app.id}</Text><Paragraph ellipsis={{ rows: 3 }}>{app.description || app.systemPrompt}</Paragraph><div className="ai-app-meta"><span>模型</span><Text code>{app.modelId || '未选择'}</Text></div><div className="ai-app-meta"><span>Prompt 版本</span><Text>v{app.promptVersion || 1}</Text></div><div className="ai-app-meta"><span>知识库</span><Text>{(app.knowledgeIds || []).join('、') || '未绑定'}</Text></div><div className="ai-app-meta"><span>API Key</span><Text code>{app.apiKeyPrefix ? app.apiKeyPrefix+'…' : '未生成'}</Text></div><Space wrap><Popconfirm title={app.apiKeyPrefix ? '轮换后旧密钥立即失效，继续吗？' : '为当前应用生成密钥？'} onConfirm={()=>rotateKey(app)}><Button>{app.apiKeyPrefix ? '轮换密钥' : '生成密钥'}</Button></Popconfirm><Button type="primary" ghost onClick={() => { setChatHistory([]); setAnswer(''); setChatApp(app); }}>在线调试</Button><Button onClick={() => { setEditingApp(app); form.setFieldsValue({ ...app, knowledgeIds: app.knowledgeIds || [], toolIds: app.toolIds || [], mcpIds: app.mcpIds || [] }); setModal(true); }}>配置</Button><Button onClick={() => openPromptHistory(app)}>Prompt 历史</Button><Button onClick={async () => { try { await jsonRequest(`/api/platform/aiapps/${encodeURIComponent(app.id)}`, { method: 'PATCH', body: JSON.stringify({ status: app.status === 'PUBLISHED' ? 'DRAFT' : 'PUBLISHED' }) }); await refresh(); } catch (e) { toast.error(e instanceof Error ? e.message : '状态更新失败'); } }}>{app.status === 'PUBLISHED' ? '撤回' : '发布'}</Button></Space></Card>)}</div>
    {!apps.length && <Card><Empty description="创建第一个 AI 应用，配置模型和系统 Prompt" /></Card>}
    <Modal title={`调试应用 · ${chatApp?.name || ''}`} open={!!chatApp} onCancel={() => setChatApp(undefined)} footer={null} width={760}><div className="ai-playground"><div className="ai-app-meta"><span>模型</span><Text>{chatApp?.modelId || '未选择'}</Text></div>{chatHistory.map((entry, index) => <Card size="small" key={index} title={entry.role === 'user' ? '用户' : '助手'}><Paragraph style={{ whiteSpace: 'pre-wrap' }}>{entry.content}</Paragraph></Card>)}<Input.TextArea rows={4} value={prompt} onChange={e => setPrompt(e.target.value)} placeholder="输入测试问题"/><Button type="primary" loading={chatBusy} onClick={() => void runChat()}>发送测试</Button>{answer && <Card size="small" title="最近响应"><Paragraph style={{ whiteSpace: 'pre-wrap' }}>{answer}</Paragraph>{streamSources.length>0&&<Text type="secondary">参考知识：{streamSources.map(x=>x.title).join('、')}</Text>}</Card>}</div></Modal>
  </>;
  if (page === 'knowledge') body = <>
    <Alert type="info" showIcon message="向量检索" description="文档按约 900 字符切块，使用登记的 embedding 模型生成向量，检索返回相似度最高的片段。" />
    <div className="knowledge-layout"><Card title="知识库" className="knowledge-list">{knowledge.length ? knowledge.map(k => <div key={k.id} className={`knowledge-item ${selectedKnowledge?.id === k.id ? 'active' : ''}`}><button className="knowledge-select" onClick={() => {setKnowledgeId(k.id);setMatches([]);}}><b>{k.name}</b><small>{k.id} · {documents.filter(d => d.knowledgeId === k.id).length} 篇文档</small></button><Button size="small" type="text" onClick={()=>{setEditingRecord(k);form.setFieldsValue(k);setModal(true);}}>编辑</Button><Popconfirm title="删除知识库及其全部文档？" onConfirm={()=>deleteRecord('knowledge',k)}><Button size="small" danger type="text">删除</Button></Popconfirm></div>) : <Empty description="先创建知识库" />}</Card><div className="knowledge-work"><Card title="导入文档"><Space direction="vertical" style={{ width: '100%' }}><Input value={docTitle} onChange={e => setDocTitle(e.target.value)} placeholder="文档标题"/><Input type="file" accept=".txt,.md,text/plain,text/markdown" onChange={e => { const file = e.target.files?.[0]; if (!file) return; setDocTitle(file.name); void file.text().then(setDocText).catch(() => toast.error('读取文件失败')); }}/><Input.TextArea rows={7} value={docText} onChange={e => setDocText(e.target.value)} placeholder="粘贴文档文本或选择 txt / md 文件，单篇最多 200 KB"/><Button type="primary" icon={<FileSearchOutlined />} disabled={!selectedKnowledge || !embeddingModels.length} onClick={() => void ingest()}>切分、向量化并入库</Button>{!embeddingModels.length && <Text type="warning">需要先登记 embedding 类型模型</Text>}</Space></Card><Card title="文档管理"><Table rowKey="id" size="small" dataSource={documents.filter(d => d.knowledgeId === selectedKnowledge?.id)} pagination={{ pageSize: 5 }} columns={[{ title: '文档', dataIndex: 'title' }, { title: '分块', dataIndex: 'chunkCount' }, { title: '创建时间', dataIndex: 'createdAt' }, { title: '操作', render: (_, row) => <Button size="small" danger onClick={() => void deleteRecord('documents', row)}>删除</Button> }]} /></Card><Card title="检索调试"><Space.Compact style={{ width: '100%' }}><Input value={query} onChange={e => setQuery(e.target.value)} onPressEnter={() => void search()} placeholder="输入问题，查看命中的知识片段"/><Button type="primary" onClick={() => void search()}>检索</Button></Space.Compact>{matches.map((m, i) => <Card size="small" key={`${m.documentId}-${i}`} className="retrieval-result" title={<Space>{m.title}<Tag color="blue">相似度 {(m.score * 100).toFixed(1)}%</Tag></Space>}>{m.text}</Card>)}</Card></div></div>
  </>;
  if (page === 'tools') body = <>
    <Alert type="warning" showIcon message="工具调用的网络边界" description="服务端仅允许调用 AI_TOOL_ALLOWED_HOSTS 中显式配置的域名。请在部署环境设置允许列表，避免开放任意 URL 造成 SSRF。" />
    <Table rowKey="id" loading={busy} dataSource={tools} pagination={{ pageSize: 8 }} columns={[{ title: '工具', dataIndex: 'name', render: (v, r) => <><b>{v}</b><Text className="block" type="secondary">{r.id}</Text></> }, { title: '说明', dataIndex: 'description' }, { title: 'HTTP 地址', dataIndex: 'url', render: v => <Text code>{v}</Text> }, { title: '状态', dataIndex: 'status', render: v => <Tag color={v === 'HEALTHY' ? 'green' : 'default'}>{v}</Tag> }, { title: '审批要求', dataIndex: 'approvalRequired', render: v => v !== false ? <Tag color="orange">需要审批</Tag> : <Tag>AI 可调用</Tag> }, { title: '操作', render: (_, r) => <Space><Button size="small" onClick={() => { setEditingRecord(r); form.setFieldsValue({ ...r, parameters: JSON.stringify(r.parameters || { type: 'object', properties: {} }, null, 2) }); setModal(true); }}>编辑</Button><Button size="small" onClick={async () => { try { await jsonRequest(`/api/platform/tools/${encodeURIComponent(r.id)}`, { method: 'PATCH', body: JSON.stringify({ status: r.status === 'HEALTHY' ? 'OFFLINE' : 'HEALTHY' }) }); await refresh(); } catch (e) { toast.error(e instanceof Error ? e.message : '更新失败'); } }}>{r.status === 'HEALTHY' ? '停用' : '启用'}</Button><Button size="small" disabled={r.approvalRequired !== false || r.status !== 'HEALTHY'} icon={<ToolOutlined />} onClick={() => void invokeTool(r.id)}>测试调用</Button></Space> }]} />
    <Card title="待处理工具审批"><Table rowKey="id" size="small" dataSource={(rows.tool_approvals || []).filter(a=>a.status==='PENDING')} pagination={{pageSize:5}} columns={[{title:'应用',dataIndex:'appId'},{title:'工具',dataIndex:'toolId'},{title:'参数',dataIndex:'arguments',render:v=><Text code>{JSON.stringify(v)}</Text>},{title:'创建时间',dataIndex:'createdAt'},{title:'操作',render:(_,r)=><Space><Popconfirm title="批准后将立即执行这个工具调用，确定吗？" onConfirm={async()=>{try{await jsonRequest(`/api/platform/tool-approvals/${encodeURIComponent(r.id)}/decide`,{method:'POST',body:JSON.stringify({approve:true})});toast.success('工具调用已批准并执行');await refresh();}catch(e){toast.error(e instanceof Error?e.message:'审批失败');}}}><Button type="primary" size="small">批准并执行</Button></Popconfirm><Button danger size="small" onClick={async()=>{try{await jsonRequest(`/api/platform/tool-approvals/${encodeURIComponent(r.id)}/decide`,{method:'POST',body:JSON.stringify({approve:false})});await refresh();}catch(e){toast.error(e instanceof Error?e.message:'拒绝失败');}}}>拒绝</Button></Space>}]} /></Card>
    <Card title="已处理审批"><Table rowKey="id" size="small" dataSource={(rows.tool_approvals || []).filter(a=>a.status!=='PENDING')} pagination={{pageSize:5}} expandable={{expandedRowRender:r=><><Paragraph>参数：{JSON.stringify(r.arguments)}</Paragraph><Paragraph>执行结果：{JSON.stringify(r.result || '未执行')}</Paragraph></>}} columns={[{title:'应用',dataIndex:'appId'},{title:'工具',render:(_,r)=>r.toolId || r.toolName},{title:'状态',dataIndex:'status',render:v=><Tag color={v==='APPROVED'?'green':'default'}>{v}</Tag>},{title:'审批时间',dataIndex:'decidedAt'}]} /></Card>
    <Card title="工具测试输入 / 最近响应" className="tool-test"><Input.TextArea rows={5} value={toolPayload} onChange={e => setToolPayload(e.target.value)} /><pre className="config">{toolResult || '调用结果显示在这里'}</pre></Card>
  </>;
  if (page === 'mcp') body = <>
    <Alert type="warning" showIcon message="MCP Streamable HTTP" description="MCP 服务目标域名必须加入 AI_MCP_ALLOWED_HOSTS。服务凭据只通过 platform-api 环境变量注入。发现后的工具可绑定到 AI 应用，由模型按 JSON Schema 调用。" />
    <Table rowKey="id" loading={busy} dataSource={rows.mcps || []} pagination={{pageSize:8}} columns={[
      {title:'服务',dataIndex:'name',render:(v,r)=><><b>{v}</b><Text className="block" type="secondary">{r.id}</Text></>},
      {title:'说明',dataIndex:'description'}, {title:'Streamable HTTP',dataIndex:'url',render:v=><Text code>{v}</Text>}, {title:'状态',dataIndex:'status',render:v=><Tag color={v==='HEALTHY'?'green':'default'}>{v||'OFFLINE'}</Tag>},
      {title:'操作',render:(_,r)=><Space><Button onClick={()=>{setEditingRecord(r);form.setFieldsValue(r);setModal(true);}}>编辑</Button><Button type="primary" disabled={r.status!=='HEALTHY'} onClick={()=>void discoverMcp(r.id)}>发现工具</Button><Button danger onClick={()=>void deleteRecord('mcps',r)}>删除</Button></Space>}
    ]}/>
    {Object.entries(mcpTools).map(([id,found])=><Card key={id} title={`发现的工具 · ${id}`}><Table rowKey="name" size="small" dataSource={found} pagination={false} columns={[
      {title:'工具名',dataIndex:'name'}, {title:'说明',dataIndex:'description'}, {title:'输入 Schema',dataIndex:'inputSchema',render:v=><Text code>{JSON.stringify(v)}</Text>},
      {title:'操作',render:(_,tool)=><Button size="small" onClick={()=>void invokeMcp(id,tool.name)}>提交审批</Button>}
    ]}/></Card>)}
    <Card title="MCP 参数 / 最近审批状态"><Input.TextArea rows={5} value={toolPayload} onChange={e=>setToolPayload(e.target.value)}/><pre className="config">{mcpResult || '调用结果显示在这里'}</pre></Card>
  </>;
  if (page === 'evals') body = <>
    <Card title={<Space><ExperimentOutlined />批量回归评测</Space>} className="eval-card"><Paragraph type="secondary">每条样例由应用模型回答，再由评测模型自动评分，可由人工复核。每批最多 50 条。</Paragraph><Select style={{width:'100%',marginBottom:12}} placeholder="选择评测应用" value={evalAppId} onChange={setEvalAppId} options={apps.map(a=>({value:a.id,label:`${a.name} · v${a.promptVersion || 1}`}))}/><Select style={{width:'100%',marginBottom:12}} placeholder="选择评测模型" value={evalJudgeId || undefined} onChange={setEvalJudgeId} options={chatModels.map(m=>({value:m.id,label:m.name+' · '+m.modelName}))}/><Input value={evalPrompt} onChange={e => setEvalPrompt(e.target.value)} placeholder="评测标准，例如是否准确、完整、无编造"/><Input.TextArea rows={6} value={evalInput} onChange={e => setEvalInput(e.target.value)} placeholder={'每行一条测试输入\n例如：如何创建一个知识库？'} style={{ marginTop: 12 }}/><Button type="primary" icon={<CheckCircleOutlined />} loading={chatBusy} style={{ marginTop: 12 }} onClick={() => void runEval()}>运行并保存评测集</Button></Card>
    <Table rowKey="id" loading={busy} expandable={{expandedRowRender:r=><><Text>Prompt v{r.promptVersion || '-'} · 自动评分理由：{r.autoReason || '未评分'}</Text><Paragraph>{r.input}</Paragraph><Paragraph style={{whiteSpace:'pre-wrap'}}>{r.output}</Paragraph></>}} dataSource={evaluations} pagination={{ pageSize: 8 }} columns={[{ title: '评测', dataIndex: 'name' }, { title: '应用', dataIndex: 'appId' }, { title: '状态', dataIndex: 'status', render: v => <Tag color={v === 'SUCCESS' ? 'green' : 'red'}>{v}</Tag> }, { title:'AI 评分',dataIndex:'autoScore',render:v=>v?`${v} / 5`:'未评分'}, { title: '人工评分', dataIndex: 'reviewScore', render: (v, row) => <Select placeholder="待评分" allowClear value={v} style={{ width: 120 }} options={[1, 2, 3, 4, 5].map(n => ({ value: n, label: `${n} / 5` }))} onChange={async score => { try { await jsonRequest(`/api/platform/evals/${encodeURIComponent(row.id)}`, { method: 'PATCH', body: JSON.stringify({ reviewScore: score ?? null, reviewedAt: new Date().toISOString() }) }); await refresh(); } catch (e) { toast.error(e instanceof Error ? e.message : '评分保存失败'); } }} /> }, { title: '运行时间', dataIndex: 'createdAt' }, { title: '输入', dataIndex: 'input', ellipsis: true }, { title: '输出', dataIndex: 'output', ellipsis: true }]} />
  </>;
  if (page === 'traces') body = <>
    <div className="page-heading"><div><Text type="secondary">价格按模型登记的每百万 token 单价估算，不包含供应商折扣和其他费用。</Text></div><Select value={costPeriod} onChange={setCostPeriod} options={[{ value: 'today', label: '今日' }, { value: 'all', label: '全部时间' }]} /></div>
    <div className="stats ai-stats"><Card><Statistic title="总调用" value={visibleTraces.length} /></Card><Card><Statistic title="成功率" value={`${visibleTraces.length ? Math.round(visibleTraces.filter(t => t.status === 'SUCCESS').length / visibleTraces.length * 100) : 0}%`} /></Card><Card><Statistic title="平均延迟" value={`${visibleTraces.length ? Math.round(visibleTraces.reduce((a, t) => a + (t.latencyMs || 0), 0) / visibleTraces.length) : 0} ms`} /></Card><Card><Statistic title="估算成本" value={`$${visibleTraces.reduce((a, t) => a + (t.costUsd || 0), 0).toFixed(4)}`} /></Card></div>
    <Table rowKey="id" loading={busy} dataSource={visibleTraces} pagination={{ pageSize: 12 }} columns={[{ title: '调用 ID', dataIndex: 'id' }, { title: '应用', dataIndex: 'appId', render: v => v || '-' }, { title: '模型 / 工具', dataIndex: 'modelId' }, { title: '类型', dataIndex: 'kind' }, { title: '状态', dataIndex: 'status', render: v => <Tag color={v === 'SUCCESS' ? 'green' : 'red'}>{v}</Tag> }, { title: '延迟', dataIndex: 'latencyMs', render: v => `${v || 0} ms` }, { title: 'Token 用量', dataIndex: 'usage', render: v => v ? `${v.prompt_tokens || 0} 输入 / ${v.completion_tokens || 0} 输出` : '-' }, { title: '估算成本', dataIndex: 'costUsd', render: v => `$${Number(v || 0).toFixed(6)}` }, { title: '时间', dataIndex: 'createdAt' }]} />
  </>;

  const fields = page === 'models' ? [['id','模型 ID'],['name','显示名称'],['provider','供应商'],['modelName','供应商模型名'],['modelType','模型能力'],['baseUrl','OpenAI 兼容 API 根地址'],['secretEnv','密钥环境变量名'],['inputPricePerMillion','输入价格 / 百万 token'],['outputPricePerMillion','输出价格 / 百万 token']] : page === 'aiapps' ? [['id','应用 ID'],['name','应用名称'],['description','用途说明'],['modelId','对话模型'],['systemPrompt','系统 Prompt'],['knowledgeIds','绑定知识库'],['toolIds','允许调用的工具'],['mcpIds','绑定 MCP 服务'],['dailyTokenLimit','每日 token 上限']] : page === 'knowledge' ? [['id','知识库 ID'],['name','知识库名称'],['description','用途说明'],['embeddingModelId','Embedding 模型']] : page === 'mcp' ? [['id','MCP 服务 ID'],['name','服务名称'],['description','用途说明'],['url','Streamable HTTP 地址'],['secretEnv','Bearer 密钥环境变量名'],['status','状态']] : [['id','工具 ID'],['name','工具名称'],['description','用途说明'],['url','HTTP 地址'],['parameters','工具参数 JSON Schema'],['secretEnv','Bearer 密钥环境变量名'],['approvalRequired','调用前需要审批']];
  const requiredKeys = new Set(page === 'models' ? ['id','name','modelType','baseUrl','modelName'] : page === 'aiapps' ? ['id','name','modelId','systemPrompt'] : page === 'knowledge' ? ['id','name'] : ['id','name','url']);
  return <>
    {context}{heading}<div className="ai-workspace">{body}</div>
    <Modal title="应用 API Key" open={!!issued} onCancel={()=>setIssued(undefined)} maskClosable={false} footer={<Button type="primary" onClick={()=>setIssued(undefined)}>已保存，关闭</Button>}>
      <Alert type="warning" showIcon message="密钥只显示一次，请立即复制。发布应用后才能调用。"/>
      {issued && <><Paragraph copyable code>{issued.key}</Paragraph><Text>使用 Bearer 认证</Text><Paragraph copyable code>{`POST /v1/apps/${encodeURIComponent(issued.id)}/chat`}</Paragraph></>}
    </Modal>
    <Modal forceRender title={page === 'models' ? (editingRecord ? `编辑模型 · ${editingRecord.name}` : '接入模型') : page === 'aiapps' ? (editingApp ? `配置应用 · ${editingApp.name}` : '创建 AI 应用') : page === 'knowledge' ? (editingRecord ? `编辑知识库 · ${editingRecord.name}` : '新建知识库') : (editingRecord ? `编辑工具 · ${editingRecord.name}` : '登记工具')} open={modal} onCancel={() => { setModal(false); setEditingApp(undefined); setEditingRecord(undefined); form.resetFields(); }} onOk={() => (page === 'aiapps' ? saveApp() : saveRecord()).catch(e => toast.error(e instanceof Error ? e.message : '保存失败'))} okText="保存配置">
      <Form form={form} layout="vertical" initialValues={page==='tools'?{approvalRequired:true}:undefined}>{fields.map(([key, label]) => <Form.Item key={key} name={key} label={label} rules={requiredKeys.has(key) ? [{ required: true, whitespace: true, message: `请填写${label}` }] : []}>
        {key === 'status' ? <Select options={[{value:'OFFLINE',label:'停用'},{value:'HEALTHY',label:'启用'}]} />
          : key === 'modelType' ? <Select options={[{ value: 'chat', label: '对话模型' }, { value: 'embedding', label: '向量模型' }]} />
          : key === 'modelId' ? <Select options={chatModels.map(x => ({ value: x.id, label: `${x.name} · ${x.modelName}` }))} />
          : key === 'embeddingModelId' ? <Select disabled={!!editingRecord && documents.some(d=>d.knowledgeId===editingRecord.id)} options={embeddingModels.map(x => ({ value: x.id, label: `${x.name} · ${x.modelName}` }))} />
          : key === 'knowledgeIds' ? <Select mode="multiple" options={knowledge.map(x => ({ value: x.id, label: x.name }))} />
          : key === 'toolIds' ? <Select mode="multiple" options={tools.filter(x => x.status === 'HEALTHY').map(x => ({ value: x.id, label: x.name + (x.approvalRequired === false ? '' : ' · 需要审批') }))} />
          : key === 'mcpIds' ? <Select mode="multiple" options={(rows.mcps || []).map(x => ({ value: x.id, label: x.name }))} />
          : key === 'systemPrompt' ? <Input.TextArea rows={5} />
          : key === 'parameters' ? <Input.TextArea rows={7} placeholder={'{"type":"object","properties":{"query":{"type":"string"}},"required":["query"],"additionalProperties":false}'} />
          : key === 'approvalRequired' ? <Select options={[{ value: true, label: '需要审批（模型不能自动调用）' }, { value: false, label: '允许 AI 应用调用' }]} />
          : key === 'inputPricePerMillion' || key === 'outputPricePerMillion' || key === 'dailyTokenLimit' ? <Input type="number" min={0} />
          : <Input disabled={key === 'id' && Boolean(editingRecord || editingApp)} />}
      </Form.Item>)}</Form>
      <Text type="secondary">凭据只配置在 platform-api 运行环境中。工具调用需将主机加入 AI_TOOL_ALLOWED_HOSTS。</Text>
    </Modal>
    <Modal title={`Prompt 历史 · ${versionApp?.name || ''}`} open={!!versionApp} onCancel={() => setVersionApp(undefined)} footer={null} width={850}>
      <Table rowKey="id" dataSource={appHistory} pagination={{ pageSize: 6 }} expandable={{ expandedRowRender: row => <div><b>System Prompt</b><Paragraph style={{ whiteSpace: 'pre-wrap' }}>{row.systemPrompt || '（空）'}</Paragraph><Text>模型：{row.modelId || '-'} · 知识库：{(row.knowledgeIds || []).join(', ') || '-'}</Text></div> }} columns={[{ title: '版本', dataIndex: 'version', render: v => `v${v}` }, { title: '模型', dataIndex: 'modelId' }, { title: '创建时间', dataIndex: 'createdAt' }, { title: '来源', dataIndex: 'restoredFrom', render: v => v ? `从 v${v} 恢复` : '配置保存' }, { title: '操作', render: (_, row) => <Button size="small" disabled={Number(row.version) === Number(versionApp?.promptVersion)} onClick={() => void restorePromptVersion(row)}>恢复为当前版本</Button> }]} />
    </Modal>
  </>;
}
