const apiBase = '/__PATH_SEGMENT__/api';

export function App() {
  return <main>
    <h1>__APP_NAME__</h1>
    <p>应用模板已就绪。直接根据业务需求实现页面与 API 联调。</p>
    <button onClick={async () => {
      const response = await fetch(`${apiBase}/health`);
      alert(response.ok ? '后端连接正常' : `后端响应 ${response.status}`);
    }}>检查后端连接</button>
  </main>;
}
