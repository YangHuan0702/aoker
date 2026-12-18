import React from 'react';
import { createRoot } from 'react-dom/client';
import { ConfigProvider } from 'antd';
import zhCN from 'antd/locale/zh_CN';
import App from './platform/App';
import './platform/styles.css';

createRoot(document.getElementById('root')!).render(<React.StrictMode><ConfigProvider locale={zhCN} theme={{ token: { colorPrimary: '#356af5', borderRadius: 9, fontFamily: 'Inter, "PingFang SC", "Microsoft YaHei", sans-serif' } }}><App /></ConfigProvider></React.StrictMode>);
