package com.pomos92.imageto3d;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * 우리 서버(server/ 폴더, Cloudflare Workers)와 이야기하는 클래스.
 * fal.ai 키는 서버에만 있고, 앱은 사용자 코드(복구 코드)로 남은 횟수를 쓰고 충전한다.
 */
public class ServerClient {
    public interface Progress { void update(String msg); }

    /** 서버가 돌려준 오류 (status 402 = 횟수 없음 등) */
    public static class ServerError extends Exception {
        public final int status;
        ServerError(int status, String msg) { super(msg); this.status = status; }
    }

    private final String base;
    private final String user;

    public ServerClient(String base, String user) {
        this.base = base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
        this.user = user;
    }

    private static byte[] readAll(InputStream in) throws Exception {
        if (in == null) return new byte[0];
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[65536];
        int n;
        while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
        in.close();
        return bo.toByteArray();
    }

    private JSONObject call(String method, String path, JSONObject body) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(base + path).openConnection();
        c.setRequestMethod(method);
        c.setConnectTimeout(20000);
        c.setReadTimeout(60000);
        c.setRequestProperty("User-Agent", "ImageTo3D-App/1.7");
        if (user != null) c.setRequestProperty("Authorization", "Bearer " + user);
        if (body != null) {
            byte[] b = body.toString().getBytes(StandardCharsets.UTF_8);
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            c.setFixedLengthStreamingMode(b.length);
            try (OutputStream os = c.getOutputStream()) { os.write(b); }
        }
        int code = c.getResponseCode();
        String txt = new String(readAll(code >= 400 ? c.getErrorStream() : c.getInputStream()), StandardCharsets.UTF_8);
        JSONObject j;
        try { j = new JSONObject(txt); } catch (Exception e) { j = new JSONObject(); }
        if (code >= 400) {
            String m = j.optString("error", "");
            throw new ServerError(code, m.isEmpty() ? "서버 오류 (" + code + ")" : m);
        }
        return j;
    }

    /** 새 사용자 만들기 → {user, basic, premium} */
    public JSONObject register() throws Exception { return call("POST", "/v1/register", new JSONObject()); }

    public JSONObject balance() throws Exception { return call("GET", "/v1/balance", null); }

    public JSONObject purchase(String productId, String token) throws Exception {
        JSONObject b = new JSONObject();
        b.put("productId", productId);
        b.put("purchaseToken", token);
        return call("POST", "/v1/purchase", b);
    }

    /**
     * 사진으로 3D 만들기. 서버가 1회 차감하고 fal.ai 에 맡긴 뒤, 끝날 때까지 물어보고, GLB 를 내려받는다.
     * onBalance 로 남은 횟수가 바뀔 때마다 알려준다.
     */
    public byte[] generate(String imageBase64, String mime, String engine, Progress p, Progress onBalance) throws Exception {
        JSONObject b = new JSONObject();
        b.put("engine", engine);
        b.put("image", imageBase64);
        b.put("mime", mime);
        p.update("AI에 맡기는 중...");
        JSONObject sub = call("POST", "/v1/generate", b);
        onBalance.update(sub.toString());
        String job = sub.getString("job");
        long start = System.currentTimeMillis();
        while (true) {
            Thread.sleep(3000);
            JSONObject s = call("GET", "/v1/job/" + job, null);
            String state = s.optString("state");
            if ("done".equals(state)) {
                onBalance.update(s.toString());
                p.update("다 됐어요. 3D 파일 받는 중...");
                return download(s.getString("modelUrl"));
            }
            if ("failed".equals(state)) {
                onBalance.update(s.toString());
                throw new ServerError(500, s.optString("error", "AI가 실패했어요 (횟수는 돌려드렸어요)"));
            }
            int q = s.isNull("queue") ? -1 : s.optInt("queue", -1);
            if ("IN_QUEUE".equals(s.optString("phase")) && q > 0) p.update("차례 기다리는 중 (앞에 " + q + "명)");
            else p.update("AI가 3D를 만드는 중...");
            if (System.currentTimeMillis() - start > 20 * 60 * 1000) throw new Exception("너무 오래 걸려요. 잠시 뒤 다시 해 주세요.");
        }
    }

    private static byte[] download(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(20000);
        c.setReadTimeout(300000);
        c.setRequestProperty("User-Agent", "ImageTo3D-App/1.7");
        int code = c.getResponseCode();
        if (code >= 400) throw new Exception("3D 파일을 받지 못했어요 (" + code + ")");
        return readAll(c.getInputStream());
    }
}
