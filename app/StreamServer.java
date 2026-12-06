package dev.dlx.app;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Locale;

public class StreamServer {

    private final int port;
    private ServerSocket socket;
    private volatile File file;
    private volatile boolean finished;
    private volatile String mime = "application/octet-stream";

    public StreamServer(int port) { this.port = port; }

    public void setFile(File f, String mimeType) {
        this.file = f;
        this.mime = mimeType;
    }

    public void markFinished() { finished = true; }

    public int start() throws Exception {
        socket = new ServerSocket(port, 8, InetAddress.getByName("127.0.0.1"));
        Thread t = new Thread(new Runnable() {
            public void run() {
                while (socket != null && !socket.isClosed()) {
                    try {
                        final Socket c = socket.accept();
                        Thread h = new Thread(new Runnable() {
                            public void run() { serve(c); }
                        });
                        h.setDaemon(true);
                        h.start();
                    } catch (Throwable ignored) { break; }
                }
            }
        });
        t.setDaemon(true);
        t.start();
        return socket.getLocalPort();
    }

    public void stop() {
        try { if (socket != null) socket.close(); } catch (Throwable ignored) { }
    }

    private void serve(Socket c) {
        try {
            InputStream in = c.getInputStream();
            ByteArrayOutputStream hb = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            while (hb.size() < 8192) {
                int r = in.read(buf);
                if (r < 0) break;
                hb.write(buf, 0, r);
                String s = new String(hb.toByteArray(), "UTF-8");
                if (s.indexOf("\r\n\r\n") >= 0) break;
            }
            String lower = new String(hb.toByteArray(), "UTF-8").toLowerCase(Locale.US);

            long start = 0;
            long end = -1;
            int ri = lower.indexOf("range:");
            if (ri >= 0) {
                String v = lower.substring(ri + 6).trim();
                int eq = v.indexOf('=');
                if (eq >= 0) {
                    String r = v.substring(eq + 1).trim();
                    int dash = r.indexOf('-');
                    if (dash >= 0) {
                        String a = r.substring(0, dash).trim();
                        String b = r.substring(dash + 1).trim();
                        int idx = 0;
                        while (idx < b.length() && Character.isDigit(b.charAt(idx))) idx++;
                        b = b.substring(0, idx);
                        if (a.length() > 0) {
                            try { start = Long.parseLong(a); } catch (Throwable ignored) { }
                        }
                        if (b.length() > 0) {
                            try { end = Long.parseLong(b); } catch (Throwable ignored) { }
                        }
                    }
                }
            }

            OutputStream out = c.getOutputStream();
            File f = file;
            if (f == null || !waitFor(start)) {
                String m = "HTTP/1.1 503 Not Ready\r\nContent-Length: 9\r\nConnection: close\r\n\r\nnot ready";
                out.write(m.getBytes("UTF-8"));
                out.flush();
                return;
            }

            RandomAccessFile raf = new RandomAccessFile(f, "r");
            boolean closed = end > start;
            long len = closed ? (end - start + 1) : -1;
            long total = finished ? raf.length() : -1;

            StringBuilder h = new StringBuilder();
            if (closed) {
                h.append("HTTP/1.1 206 Partial Content\r\n");
                h.append("Content-Range: bytes ").append(start).append('-').append(end)
                 .append('/').append(total > 0 ? String.valueOf(total) : "*").append("\r\n");
                h.append("Content-Length: ").append(len).append("\r\n");
            } else {
                h.append("HTTP/1.1 200 OK\r\n");
            }
            h.append("Content-Type: ").append(mime).append("\r\n");
            h.append("Accept-Ranges: bytes\r\n");
            h.append("Connection: close\r\n\r\n");
            out.write(h.toString().getBytes("UTF-8"));
            out.flush();

            send(raf, out, start, len);
            try { raf.close(); } catch (Throwable ignored) { }
            try { out.flush(); } catch (Throwable ignored) { }
            try { c.close(); } catch (Throwable ignored) { }
        } catch (Throwable ignored) {
            try { c.close(); } catch (Throwable ignored2) { }
        }
    }

    private boolean waitFor(long pos) {
        long deadline = System.currentTimeMillis() + 30000L;
        while (System.currentTimeMillis() < deadline) {
            File f = file;
            if (f != null && f.length() > pos) return true;
            if (finished) return true;
            try { Thread.sleep(120); } catch (InterruptedException ignored) { }
        }
        return false;
    }

    private void send(RandomAccessFile raf, OutputStream out, long from, long want) throws Exception {
        byte[] buf = new byte[65536];
        long sent = 0;
        long pos = from;
        raf.seek(from);
        while (want < 0 || sent < want) {
            long avail = raf.length();
            if (pos >= avail) {
                if (finished) break;
                if (!waitFor(pos)) break;
                avail = raf.length();
                if (pos >= avail) continue;
            }
            long room = avail - pos;
            if (want >= 0 && room > (want - sent)) room = want - sent;
            int max = (int) Math.min((long) buf.length, room);
            if (max <= 0) break;
            int r = raf.read(buf, 0, max);
            if (r <= 0) continue;
            out.write(buf, 0, r);
            out.flush();
            sent += r;
            pos += r;
        }
    }

    public static String guessMime(String url) {
        String u = url.toLowerCase(Locale.US);
        int q = u.indexOf('?');
        if (q > 0) u = u.substring(0, q);
        if (u.endsWith(".mp4") || u.endsWith(".m4v")) return "video/mp4";
        if (u.endsWith(".mkv")) return "video/x-matroska";
        if (u.endsWith(".webm")) return "video/webm";
        if (u.endsWith(".ts")) return "video/mp2t";
        if (u.endsWith(".mp3")) return "audio/mpeg";
        if (u.endsWith(".m4a")) return "audio/mp4";
        if (u.endsWith(".avi")) return "video/x-msvideo";
        if (u.endsWith(".mov")) return "video/quicktime";
        return "application/octet-stream";
    }
}
