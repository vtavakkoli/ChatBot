package ai.chatbot.litert;

import org.junit.Test;
import java.io.StringReader;
import java.io.IOException;
import static org.junit.Assert.*;

import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.json.JSONObject;
public class McpClientTest {
    @Test public void restrictEndpoints() throws Exception {
        new McpClient("http://127.0.0.1:8000/mcp");
        new McpClient("https://example.org/mcp");
        assertThrows(IllegalArgumentException.class, () -> new McpClient("http://example.org/mcp"));
        assertThrows(IllegalArgumentException.class, () -> new McpClient("https://token@example.org/mcp"));
    }
    @Test public void jsonAndEvents() throws Exception {
        String body = "{\"jsonrpc\":\"2.0\",\"id\":2,\"result\":{\"n\":3}}";
        String sse = "data: {\"jsonrpc\":\"2.0\",\"method\":\"progress\"}\n\ndata: " + body + "\n\n";
        assertEquals(3, McpClient.read(new StringReader(body), false, 2).getInt("n"));
        assertEquals(3, McpClient.read(new StringReader(sse), true, 2).getInt("n"));
        assertThrows(IOException.class, () -> McpClient.read(new StringReader(body), false, 1));
    }
    private static MockResponse reply(int id, JSONObject result) throws Exception {
        return new MockResponse().setHeader("Content-Type", "application/json")
                .setBody(new JSONObject().put("jsonrpc","2.0").put("id",id)
                        .put("result",result).toString());
    }

    @Test public void sessionLifecycleAndPrimedStream() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.start();
            server.enqueue(reply(1, new JSONObject().put("protocolVersion","2025-11-25"))
                    .setHeader("Mcp-Session-Id","session-1"));
            server.enqueue(new MockResponse().setResponseCode(202));
            server.enqueue(reply(2, new JSONObject().put("tools",new org.json.JSONArray()
                    .put(new JSONObject().put("name","places")))));
            JSONObject response = new JSONObject().put("jsonrpc","2.0").put("id",3)
                    .put("result",new JSONObject().put("structuredContent",new JSONObject().put("count",5)));
            server.enqueue(new MockResponse().setHeader("Content-Type","text/event-stream")
                    .setBody("id: 42\ndata:\n\ndata: " + response + "\n\n"));
            server.enqueue(new MockResponse().setResponseCode(204));
            try (McpClient client = new McpClient(server.url("/mcp").toString())) {
                assertEquals("places",client.discover().get(0).getString("name"));
                String result = client.call("places",new JSONObject().put("limit",5));
                assertEquals(5,new JSONObject(result).getInt("count"));
            }
            assertEquals(5, server.getRequestCount());
            for (String method : new String[]{"initialize","notifications/initialized","tools/list","tools/call"}) {
                RecordedRequest request = server.takeRequest();
                assertEquals(method, new JSONObject(request.getBody().readUtf8()).getString("method"));
                if (!method.equals("initialize")) {
                    assertEquals("session-1",request.getHeader("Mcp-Session-Id"));
                    assertEquals("2025-11-25",request.getHeader("MCP-Protocol-Version"));
                }
            }
            assertEquals("DELETE",server.takeRequest().getMethod());
        }
    }
}
