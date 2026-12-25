package com.aoker.platform.ai;

import com.aoker.platform.records.PlatformRecord;
import com.aoker.platform.records.PlatformRecordMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;
import org.springframework.web.server.ResponseStatusException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class AiRuntimeControllerTest {
    private final PlatformRecordMapper records = mock(PlatformRecordMapper.class);
    private final RestClient.Builder builder = mock(RestClient.Builder.class);
    private final RestClient client = mock(RestClient.class);
    private final ObjectMapper json = new ObjectMapper();
    private AiRuntimeController controller;

    @BeforeEach
    void setup() {
        when(builder.requestFactory(any())).thenReturn(builder);
        when(builder.build()).thenReturn(client);
        controller = new AiRuntimeController(records, json, builder,
                "tools.example.test", "models.example.test");
    }

    @Test
    void chatRefusesModelOutsideConfiguredHostAllowList() throws Exception {
        when(records.findOne("models", "chat")).thenReturn(new PlatformRecord("models", "chat", """
                {"id":"chat","name":"Chat","modelName":"x","modelType":"chat",
                 "baseUrl":"https://169.254.169.254/latest","status":"HEALTHY"}
                """));
        var error = assertThrows(ResponseStatusException.class, () -> controller.chat(json.readTree("""
                {"modelId":"chat","messages":[{"role":"user","content":"hi"}]}
                """)));
        assertEquals(403, error.getStatusCode().value());
        verify(client, never()).post();
        verify(records).insert(argThat(row -> row.resource().equals("traces") && row.payload().contains("FAILED")));
    }

    @Test
    void toolWithApprovalRequirementCannotBeInvokedFromToolEndpoint() throws Exception {
        when(records.findOne("tools", "write-data")).thenReturn(new PlatformRecord("tools", "write-data", """
                {"id":"write-data","url":"https://tools.example.test/write","status":"HEALTHY","approvalRequired":true}
                """));
        var error = assertThrows(ResponseStatusException.class, () -> controller.invokeTool("write-data", json.readTree("{}")));
        assertEquals(403, error.getStatusCode().value());
        verify(client, never()).post();
    }

    @Test
    void knowledgeSearchRejectsEmbeddingModelDifferentFromKnowledgeConfiguration() throws Exception {
        when(records.findOne("knowledge", "handbook")).thenReturn(new PlatformRecord("knowledge", "handbook", """
                {"id":"handbook","embeddingModelId":"embed-v2"}
                """));
        var error = assertThrows(ResponseStatusException.class, () -> controller.searchKnowledge("handbook", json.readTree("""
                {"query":"deployment","embeddingModelId":"embed-v1"}
                """)));
        assertEquals(409, error.getStatusCode().value());
        verify(client, never()).post();
    }

    @Test
    void boundToolIsAdvertisedAndItsResultReachesNextModelTurn() throws Exception {
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        var bodies = new java.util.concurrent.CopyOnWriteArrayList<com.fasterxml.jackson.databind.JsonNode>();
        server.createContext("/", exchange -> {
            bodies.add(json.readTree(exchange.getRequestBody()));
            String response = switch (bodies.size()) {
                case 1 -> """
                    {"choices":[{"message":{"role":"assistant","tool_calls":[{"id":"call1",
                    "function":{"name":"lookup","arguments":"{}"}}]}}]}
                    """;
                case 2 -> "{\"value\":42}";
                default -> "{\"choices\":[{\"message\":{\"content\":\"done\"}}]}";
            };
            byte[] bytes = response.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type","application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            when(records.findOne("aiapps","demo")).thenReturn(new PlatformRecord("aiapps","demo","""
                    {"modelId":"chat","toolIds":["lookup"],"dailyTokenLimit":1000}
                    """));
            when(records.appTokens(eq("demo"), any())).thenReturn(0L);
            when(records.reserveAppTokens(eq("demo"), any(), anyLong(), eq(1000L))).thenReturn(1);
            when(records.findOne("models","chat")).thenReturn(new PlatformRecord("models","chat","""
                    {"baseUrl":"%s","modelName":"chat"}
                    """.formatted(base)));
            when(records.findOne("tools","lookup")).thenReturn(new PlatformRecord("tools","lookup","""
                    {"id":"lookup","url":"%s/lookup","status":"HEALTHY","approvalRequired":false,
                     "parameters":{"type":"object","properties":{}}}
                    """.formatted(base)));
            var live = new AiRuntimeController(records, json, RestClient.builder(), "127.0.0.1", "127.0.0.1");
            var result = live.chatApplication("demo", json.createObjectNode().put("message","hi"));
            assertEquals("done", result.at("/choices/0/message/content").asText());
            assertEquals("lookup", bodies.getFirst().at("/tools/0/function/name").asText());
            assertEquals("call1", bodies.getLast().at("/messages/3/tool_call_id").asText());
            assertTrue(bodies.getLast().at("/messages/3/content").asText().contains("42"));
            verify(records, times(2)).reserveAppTokens(eq("demo"), any(), anyLong(), eq(1000L));
            verify(records, times(2)).settleAppTokens(eq("demo"), any(), anyLong(), anyLong(), eq(1000L));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void mcpRequestsPerformInitializeAndCallWithAllowlistedHost() throws Exception {
        var methods = new java.util.concurrent.CopyOnWriteArrayList<String>();
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", exchange -> {
            var body = json.readTree(exchange.getRequestBody());
            methods.add(body.path("method").asText());
            assertEquals("2025-11-25", exchange.getRequestHeaders().getFirst("MCP-Protocol-Version"));
            if (!body.path("method").asText().equals("initialize")) assertEquals("session-1", exchange.getRequestHeaders().getFirst("Mcp-Session-Id"));
            if (body.path("method").asText().equals("notifications/initialized")) {
                exchange.sendResponseHeaders(202, -1); exchange.close(); return;
            }
            String result = body.path("method").asText().equals("initialize")
                    ? "{\"protocolVersion\":\"2025-11-25\",\"capabilities\":{},\"serverInfo\":{\"name\":\"test\",\"version\":\"1\"}}"
                    : body.path("method").asText().equals("tools/list")
                    ? "{\"tools\":[{\"name\":\"echo\",\"inputSchema\":{\"type\":\"object\",\"properties\":{\"query\":{\"type\":\"string\"}}}}]}"
                    : "{\"content\":[{\"type\":\"text\",\"text\":\"hello\"}]}";
            byte[] response = ("{\"jsonrpc\":\"2.0\",\"id\":" + json.writeValueAsString(body.path("id")) + ",\"result\":" + result + "}")
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            if (body.path("method").asText().equals("initialize")) exchange.getResponseHeaders().set("Mcp-Session-Id", "session-1");
            exchange.sendResponseHeaders(200, response.length); exchange.getResponseBody().write(response); exchange.close();
        });
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp";
            when(records.findOne("mcps", "local")).thenReturn(new PlatformRecord("mcps", "local", "{\"url\":\"" + url + "\",\"status\":\"HEALTHY\"}"));
            var live = new AiRuntimeController(records, json, RestClient.builder(), "", "", "127.0.0.1");
            assertEquals("echo", live.listMcpTools("local").path("tools").path(0).path("name").asText());
            when(records.insert(any())).thenReturn(1);
            var pending = live.callMcpTool("local", json.readTree("{\"name\":\"echo\",\"arguments\":{\"query\":\"hello\\nworld\"}}"));
            assertEquals("PENDING_APPROVAL", pending.path("status").asText());
            String approvalId = pending.path("approvalId").asText();
            when(records.lockOne(eq("tool_approvals"), eq(approvalId))).thenReturn(new PlatformRecord("tool_approvals", approvalId,
                    "{\"id\":\""+approvalId+"\",\"kind\":\"MCP_TOOL\",\"serverId\":\"local\",\"toolName\":\"echo\",\"appId\":\"app\",\"status\":\"PENDING\",\"arguments\":{\"query\":\"hello\\nworld\"},\"inputSchema\":{\"type\":\"object\",\"properties\":{\"query\":{\"type\":\"string\"}}}}"));
            assertEquals("hello", live.decideToolApproval(approvalId, json.createObjectNode().put("approve", true))
                    .path("result").path("content").path(0).path("text").asText());
            assertEquals(9, methods.size());
            assertEquals(List.of("initialize", "notifications/initialized", "tools/list", "initialize", "notifications/initialized", "tools/list", "initialize", "notifications/initialized", "tools/call"), methods);
        } finally { server.stop(0); }
    }

    @Test
    void applicationStreamingForwardsSseFramesAndRecordsUsage() throws Exception {
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            String data = "data: {\"choices\":[{\"delta\":{\"content\":\"hello\"}}]}\\n\\ndata: [DONE]\\n\\n";
            byte[] bytes = data.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, bytes.length); exchange.getResponseBody().write(bytes); exchange.close();
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            when(records.findOne("aiapps", "stream")).thenReturn(new PlatformRecord("aiapps", "stream", "{\"modelId\":\"chat\",\"systemPrompt\":\"Hi\"}"));
            when(records.findOne("models", "chat")).thenReturn(new PlatformRecord("models", "chat", "{\"baseUrl\":\"" + base + "\",\"modelName\":\"chat\"}"));
            var live = new AiRuntimeController(records, json, RestClient.builder(), "", "127.0.0.1");
            var stream = live.streamApplication("stream", json.createObjectNode().put("message", "hello"));
            var output = new java.io.ByteArrayOutputStream();
            stream.writeTo(output);
            assertTrue(output.toString(java.nio.charset.StandardCharsets.UTF_8).contains("data: [DONE]"));
            verify(records).insert(argThat(row -> row.resource().equals("traces") && row.payload().contains("chat-stream")));
        } finally { server.stop(0); }
    }

    @Test
    void automaticJudgeReturnsValidatedFivePointScore() throws Exception {
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            String response = "{\"choices\":[{\"message\":{\"content\":\"{\\\"score\\\":4,\\\"reason\\\":\\\"准确且清晰\\\"}\"}}]}";
            byte[] bytes = response.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length); exchange.getResponseBody().write(bytes); exchange.close();
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            when(records.findOne("models", "judge")).thenReturn(new PlatformRecord("models", "judge", "{\"baseUrl\":\"" + base + "\",\"modelName\":\"judge\"}"));
            var result = new AiRuntimeController(records, json, RestClient.builder(), "", "127.0.0.1")
                    .scoreEvaluation(json.readTree("{\"modelId\":\"judge\",\"criterion\":\"正确\",\"input\":\"问题\",\"output\":\"答案\"}"));
            assertEquals(4, result.path("score").asInt());
            assertEquals("准确且清晰", result.path("reason").asText());
        } finally { server.stop(0); }
    }
}
