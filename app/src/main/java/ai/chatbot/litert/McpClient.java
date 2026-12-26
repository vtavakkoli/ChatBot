package ai.chatbot.litert;

import org.json.JSONArray;
import org.json.JSONObject;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** A single short-lived, explicitly selected MCP tool session. */
final class McpClient implements AutoCloseable {
    private final URL endpoint;
    private String session;
    private String protocol = "2025-06-18";
    private int sequence;

    McpClient(String address) throws Exception {
        URI uri = new URI(address);
        String host = uri.getHost();
        boolean loopback = "localhost".equals(host) || "127.0.0.1".equals(host);
        if (host == null || uri.getRawUserInfo() != null || uri.getRawFragment() != null
                || uri.getRawQuery() != null || (!"https".equals(uri.getScheme())
                && !(loopback && "http".equals(uri.getScheme())))) {
            throw new IllegalArgumentException("Use HTTPS or HTTP on localhost, without credentials or query parameters.");
        }
        endpoint = uri.toURL();
    }

    private HttpURLConnection connection(String method) throws IOException {
        HttpURLConnection c = (HttpURLConnection) endpoint.openConnection();
        c.setRequestMethod(method);
        c.setConnectTimeout(8000);
        c.setReadTimeout(20000);
        c.setInstanceFollowRedirects(false);
        c.setUseCaches(false);
        c.setRequestProperty("Accept", "application/json, text/event-stream");
        c.setRequestProperty("MCP-Protocol-Version", protocol);
        if (session != null) c.setRequestProperty("Mcp-Session-Id", session);
        return c;
    }

    static JSONObject read(Reader stream, boolean sse, int id) throws Exception {
        StringBuilder data = new StringBuilder();
        StringBuilder line = new StringBuilder();
        long deadline = System.nanoTime() + 30_000_000_000L;
        for (int i = 0; i < 524288 && System.nanoTime() < deadline; i++) {
            int c = stream.read();
            if (!sse) {
                if (c == -1) return checked(new JSONObject(data.toString()), id);
                data.append((char)c);
            } else if (c == '\n' || c == -1) {
                String field = line.toString();
                line.setLength(0);
                if (field.startsWith("data:")) data.append(field.substring(5)).append('\n');
                if ((field.isEmpty() || c == -1) && data.length() > 0) {
                    String payload = data.toString().trim();
                    data.setLength(0);
                    // An SSE stream can prime the reconnect cursor with an empty data event.
                    if (payload.isEmpty()) continue;
                    JSONObject msg = new JSONObject(payload);
                    if (msg.optInt("id", -1) == id) return checked(msg, id);
                }
                if (c == -1) break;
            } else if (c != '\r') line.append((char)c);
        }
        throw new IOException("Incomplete, oversized or timed-out MCP response");
    }

    private static JSONObject checked(JSONObject msg, int id) throws Exception {
        if (!"2.0".equals(msg.optString("jsonrpc")) || msg.optInt("id", -1) != id
                || msg.has("error")) throw new IOException("MCP request failed or response ID did not match");
        return msg.getJSONObject("result");
    }

    private JSONObject rpc(String method, JSONObject params) throws Exception {
        boolean notify = method.startsWith("notifications/");
        JSONObject payload = new JSONObject().put("jsonrpc", "2.0").put("method", method).put("params", params);
        if (!notify) payload.put("id", ++sequence);
        HttpURLConnection c = connection("POST");
        try {
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            byte[] body = payload.toString().getBytes(StandardCharsets.UTF_8);
            c.setFixedLengthStreamingMode(body.length);
            try (java.io.OutputStream out = c.getOutputStream()) { out.write(body); }
            int code = c.getResponseCode();
            if (code < 200 || code >= 300) throw new IOException("MCP HTTP " + code);
            if ("initialize".equals(method)) {
                session = c.getHeaderField("Mcp-Session-Id");
                if (session != null && !session.matches("[!-~]{1,1024}")) {
                    session = null;
                    throw new IOException("Invalid MCP session");
                }
            }
            if (notify) return new JSONObject();
            try (Reader in = new BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8))) {
                return read(in, String.valueOf(c.getContentType()).startsWith("text/event-stream"), sequence);
            }
        } finally { c.disconnect(); }
    }

    List<JSONObject> discover() throws Exception {
        JSONObject info = new JSONObject().put("name","LiteRT Chat").put("version","1.0");
        JSONObject init = rpc("initialize", new JSONObject().put("protocolVersion", protocol)
                .put("clientInfo", info).put("capabilities", new JSONObject()));
        String version = init.getString("protocolVersion");
        if (!protocol.equals(version) && !"2025-03-26".equals(version) && !"2025-11-25".equals(version))
            throw new IOException("Unsupported MCP protocol");
        protocol = version;
        rpc("notifications/initialized", new JSONObject());
        List<JSONObject> tools = new ArrayList<>();
        String cursor = "";
        for (int page = 0; page < 10; page++) {
            JSONObject request = new JSONObject();
            if (!cursor.isEmpty()) request.put("cursor", cursor);
            JSONObject response = rpc("tools/list", request);
            JSONArray list = response.getJSONArray("tools");
            for (int n = 0; n < list.length(); n++) {
                JSONObject tool = list.getJSONObject(n);
                if (tool.getString("name").matches("[A-Za-z0-9._-]{1,128}")) tools.add(tool);
            }
            cursor = response.optString("nextCursor", "");
            if (cursor.isEmpty()) return tools;
        }
        throw new IOException("Too many tool pages");
    }

    String call(String name, JSONObject args) throws Exception {
        JSONObject result = rpc("tools/call", new JSONObject().put("name", name).put("arguments", args));
        if (result.optBoolean("isError")) throw new IOException("Tool reported an error");
        if (result.has("structuredContent")) return result.getJSONObject("structuredContent").toString();
        JSONArray parts = result.getJSONArray("content");
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < parts.length(); i++) {
            JSONObject part = parts.getJSONObject(i);
            if ("text".equals(part.optString("type"))) text.append(part.getString("text")).append('\n');
        }
        if (text.toString().trim().isEmpty()) throw new IOException("No text returned by tool");
        return text.toString();
    }

    @Override public void close() {
        if (session == null) return;
        try {
            HttpURLConnection c = connection("DELETE");
            try { c.getResponseCode(); } finally { c.disconnect(); }
        } catch (IOException ignored) { /* Session expiry is server-managed. */ }
        session = null;
    }
}
