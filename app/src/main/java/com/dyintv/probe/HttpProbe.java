package com.dyintv.probe;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * 播放地址自检：用和播放器完全一样的请求头去敲一次，看服务器到底回了什么。
 *
 * ExoPlayer 的错误码太粗——TLS 握手失败、DNS 不通、403 防盗链，全都可能
 * 报成 2004(IO_UNSPECIFIED)。只看到 2004 只能猜，这里拿真实状态码。
 */
public final class HttpProbe {

    private HttpProbe() {}

    /** 返回一行人类可读的结论，例如 "200  206 Partial  video/mp4  512KB" */
    public static String check(String url) {
        if (url == null || url.isEmpty()) return "地址为空";

        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setRequestMethod("GET");
            c.setConnectTimeout(6000);
            c.setReadTimeout(6000);
            c.setInstanceFollowRedirects(true);
            c.setRequestProperty("Range", "bytes=0-1023");
            c.setRequestProperty("Referer", "https://www.douyin.com/");
            c.setRequestProperty("Origin", "https://www.douyin.com");
            c.setRequestProperty("User-Agent", FeedEngine.DESKTOP_UA);

            int code = c.getResponseCode();
            String type = c.getHeaderField("Content-Type");
            String len = c.getHeaderField("Content-Length");
            String range = c.getHeaderField("Content-Range");
            String server = c.getHeaderField("Server");

            StringBuilder sb = new StringBuilder();
            sb.append(code).append(' ').append(c.getResponseMessage());
            if (type != null) sb.append("  ").append(type);
            if (range != null) sb.append("  ").append(range);
            else if (len != null) sb.append("  ").append(len).append("B");
            if (server != null) sb.append("  [").append(server).append(']');

            // 读一点，确认是真的有数据而不是个空壳
            if (code == 200 || code == 206) {
                InputStream in = c.getInputStream();
                byte[] buf = new byte[1024];
                int n = in.read(buf);
                in.close();
                sb.append("\n首包 ").append(Math.max(n, 0)).append(" 字节");
            }

            if (code == 403) sb.append("\n→ 防盗链拒绝，签名/Referer 不匹配");
            else if (code == 404) sb.append("\n→ 地址已过期");
            else if (code >= 500) sb.append("\n→ 服务端错误");

            return sb.toString();
        } catch (javax.net.ssl.SSLException e) {
            return "TLS 失败: " + e.getClass().getSimpleName() + " " + brief(e)
                    + "\n→ 该 CDN 节点这条地址走 https 不通，需要 http";
        } catch (java.net.UnknownHostException e) {
            return "域名解析失败: " + brief(e) + "\n→ 这台的 DNS 解析不了这个 CDN 域名";
        } catch (java.net.SocketTimeoutException e) {
            return "连接超时\n→ 网络到不了这个 CDN 节点";
        } catch (Throwable e) {
            return e.getClass().getSimpleName() + ": " + brief(e);
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private static String brief(Throwable e) {
        String m = e.getMessage();
        if (m == null) return "";
        int nl = m.indexOf('\n');
        if (nl > 0) m = m.substring(0, nl);
        return m.length() > 70 ? m.substring(0, 70) + "…" : m;
    }
}
