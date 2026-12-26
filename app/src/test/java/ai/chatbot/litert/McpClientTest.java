package ai.chatbot.litert;

import org.junit.Test;
import java.io.StringReader;
import java.io.IOException;
import static org.junit.Assert.*;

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
}
