package com.tsinghua.dmgcpp;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/** 轻量 HTTP 客户端：对接 dmg-server（/v1/**），不引入新依赖。 */
@Component
public class DmgCppClient {

    private static final Logger log = LoggerFactory.getLogger(DmgCppClient.class);

    private final ObjectMapper om = new ObjectMapper();

    @Autowired
    private DmgCppProperties properties;

    public boolean health() {
        try {
            Map<String, Object> r = request("GET", "/v1/health", null, 3000);
            return "UP".equalsIgnoreCase(String.valueOf(r.get("status")));
        } catch (Exception e) {
            return false;
        }
    }

    public Map<String, Object> catalog() throws IOException {
        return request("GET", "/v1/catalog", null, 10000);
    }

    public Map<String, Object> prepareAfo(String sessionId, String workDir, Map<String, Object> config) throws IOException {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("sessionId", sessionId);
        body.put("workDir", normalize(workDir));
        body.put("config", config);
        return request("POST", "/v1/sessions/afo/prepare", body, 15000);
    }

    public Map<String, Object> prepareFullmode(String sessionId, String workDir, Map<String, Object> config) throws IOException {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("sessionId", sessionId);
        body.put("workDir", normalize(workDir));
        body.put("config", config);
        return request("POST", "/v1/sessions/fullmode/prepare", body, 15000);
    }

    /** sub: status / live / channels / result / stream / live-stream（GET） */
    public Map<String, Object> sessionGet(String sessionId, String sub) throws IOException {
        return request("GET", "/v1/sessions/" + enc(sessionId) + "/" + sub, null, 10000);
    }

    /** sub: run / command / save / close（POST，写 inbox 文件） */
    public Map<String, Object> sessionCommand(String sessionId, String sub, Map<String, Object> command) throws IOException {
        return request("POST", "/v1/sessions/" + enc(sessionId) + "/" + sub,
                command == null ? new LinkedHashMap<String, Object>() : command, 10000);
    }

    public Map<String, Object> submitTask(String featureId, String action, String workDir, Map<String, Object> config) throws IOException {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("featureId", featureId);
        body.put("action", action);
        if (workDir != null && !workDir.isEmpty()) body.put("workDir", normalize(workDir));
        body.put("config", config == null ? new LinkedHashMap<String, Object>() : config);
        return request("POST", "/v1/tasks", body, 15000);
    }

    public Map<String, Object> taskStatus(String jobId) throws IOException {
        return request("GET", "/v1/tasks/" + enc(jobId) + "/status", null, 10000);
    }

    public Map<String, Object> taskResult(String jobId) throws IOException {
        return request("GET", "/v1/tasks/" + enc(jobId) + "/result", null, 30000);
    }

    public Map<String, Object> taskStop(String jobId) throws IOException {
        return request("POST", "/v1/tasks/" + enc(jobId) + "/stop", new LinkedHashMap<String, Object>(), 10000);
    }

    /** 简单轮询任务终态；超时返回最后一次 status。 */
    public Map<String, Object> waitTask(String jobId, long timeoutMs) throws IOException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        Map<String, Object> last = null;
        while (System.currentTimeMillis() < deadline) {
            try {
                last = taskStatus(jobId);
                String st = String.valueOf(last.get("status"));
                if ("COMPLETED".equalsIgnoreCase(st) || "FAILED".equalsIgnoreCase(st)
                        || "STOPPED".equalsIgnoreCase(st)) {
                    return last;
                }
            } catch (IOException e) {
                log.debug("dmg-cpp 任务状态读取中: {}", e.getMessage());
            }
            sleep(300);
        }
        return last == null ? new LinkedHashMap<String, Object>() : last;
    }

    private Map<String, Object> request(String method, String path, Object body, int timeoutMs) throws IOException {
        String url = properties.getBaseUrl().replaceAll("/+$", "") + path;
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setRequestMethod(method);
        conn.setConnectTimeout(timeoutMs);
        conn.setReadTimeout(timeoutMs);
        conn.setUseCaches(false);
        if (body != null) {
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            byte[] bytes = om.writeValueAsBytes(body);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(bytes);
            }
        }
        int code = conn.getResponseCode();
        InputStream in = code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream();
        String text = readAll(in);
        conn.disconnect();
        if (text == null || text.trim().isEmpty()) {
            if (code >= 200 && code < 300) return new LinkedHashMap<String, Object>();
            throw new IOException("dmg-cpp HTTP " + code + " " + path + " 空响应");
        }
        Map<String, Object> parsed;
        try {
            parsed = om.readValue(text, new TypeReference<Map<String, Object>>() { });
        } catch (Exception e) {
            throw new IOException("dmg-cpp 响应不是JSON: " + path + " -> " + abbreviate(text), e);
        }
        if (code >= 200 && code < 300) return parsed;
        throw new IOException("dmg-cpp HTTP " + code + " " + path + " -> " + abbreviate(text));
    }

    private static String readAll(InputStream in) throws IOException {
        if (in == null) return null;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        try { in.close(); } catch (Exception ignore) { }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    private static String enc(String s) {
        try {
            return URLEncoder.encode(s, "UTF-8");
        } catch (Exception e) {
            return s;
        }
    }

    private static String normalize(String p) {
        return p == null ? "" : p.replace('\\', '/');
    }

    private static String abbreviate(String s) {
        if (s == null) return "";
        return s.length() <= 500 ? s : s.substring(0, 500) + "...";
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
