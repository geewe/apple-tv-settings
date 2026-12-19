package com.tvbox.appletvsettings;

import android.content.Context;
import android.net.wifi.WifiManager;
import android.os.Handler;
import android.os.Looper;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.StandardProtocolFamily;
import java.net.StandardSocketOptions;
import java.net.Inet4Address;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.nio.ByteBuffer;
import java.nio.channels.DatagramChannel;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketAddress;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-Java DLNA / UPnP AV MediaRenderer (music, video, pictures casting).
 */
public class DlnaServer {

    static {
        try { System.setProperty("java.net.preferIPv4Stack", "true"); } catch (Throwable ignore) {}
    }

    public interface Listener {
        void onDlnaChanged();
    }

    private static DlnaServer instance;
    public static DlnaServer get() { return instance; }

    private final Context ctx;
    private final Handler main = new Handler(Looper.getMainLooper());
    private Listener listener;
    private volatile boolean running = false;
    private int port = 49494;
    private String uuid;
    private String friendlyName = "Play";
    private MulticastSocket ssdpSocket;
    private DatagramSocket ssdpDs;
    private DatagramChannel ssdpChannel;
    private DatagramChannel ssdpSend;
    private DatagramSocket ssdpSendSocket;
    private ServerSocket httpServer;
    private Thread ssdpThread, httpThread, notifyThread;
    private WifiManager.MulticastLock mlock;
    private final Object httpLock = new Object();

    // transport state
    private volatile String transportState = "NO_MEDIA_PRESENT";
    private volatile String currentUri = "";
    private volatile String currentMeta = "";
    private volatile String currentTitle = "";
    private volatile String currentMime = "";
    private volatile String currentKind = "video";
    private volatile String currentArt = "";
    private volatile String currentArtist = "";
    private volatile String currentAlbum = "";
    private volatile int volume = 50;
    private volatile boolean muted = false;
    private volatile String lastClient = "";

    public static final String AVT = "urn:schemas-upnp-org:service:AVTransport:1";
    public static final String RC = "urn:schemas-upnp-org:service:RenderingControl:1";
    public static final String CM = "urn:schemas-upnp-org:service:ConnectionManager:1";
    private static final String DEVICE_TYPE = "urn:schemas-upnp-org:device:MediaRenderer:1";

    public DlnaServer(Context ctx) {
        this.ctx = ctx.getApplicationContext();
        instance = this;
        String mac = "001122334455";
        try {
            NetworkInterface ni = NetworkInterface.getByName("wlan0");
            if (ni == null) ni = NetworkInterface.getByInetAddress(InetAddress.getByName("127.0.0.1"));
        } catch (Throwable ignore) {}
        uuid = "uuid:6d2f9a10-5c4e-4e42-9d6a-" + mac + "";
        // randomize to avoid collision across boxes but keep stable per boot (fine)
        uuid = "uuid:" + java.util.UUID.nameUUIDFromBytes(("tvbox-appletv-dlna-" + android.os.Build.SERIAL).getBytes());
    }

    public void setListener(Listener l) { listener = l; }
    public boolean isRunning() { return running; }
    public int getPort() { return port; }
    public String getFriendlyName() { return friendlyName; }
    public void setFriendlyName(String name) { if (name != null && !name.trim().isEmpty()) friendlyName = name.trim(); }
    public String getTransportState() { return transportState; }
    public String getCurrentTitle() { return currentTitle; }
    public String getCurrentKind() { return currentKind; }
    public String getCurrentUri() { return currentUri; }

    public synchronized boolean start() {
        if (running) return true;
        try {
            running = true;
            // multicast lock for SSDP
            try {
                WifiManager wm = (WifiManager) ctx.getSystemService(Context.WIFI_SERVICE);
                if (wm != null) {
                    mlock = wm.createMulticastLock("dlna-ssdp");
                    mlock.setReferenceCounted(false);
                    mlock.acquire();
                }
            } catch (Throwable ignore) {}

            // pick a free port
            ServerSocket ss = null;
            for (int p = 49494; p < 49510; p++) {
                try { ss = new ServerSocket(); ss.setReuseAddress(true); ss.bind(new InetSocketAddress(p)); port = p; break; }
                catch (Throwable ignore) { try { if (ss != null) ss.close(); } catch (Throwable ignore2) {} ss = null; }
            }
            if (ss == null) throw new IOException("no free http port");
            httpServer = ss;

            // SSDP socket: force IPv4 so IPv4 multicast / unicast discovery works
            InetAddress group = InetAddress.getByName("239.255.255.250");
            boolean ssdpReady = false;
            try {
                DatagramChannel ch = DatagramChannel.open(StandardProtocolFamily.INET);
                ch.setOption(StandardSocketOptions.SO_REUSEADDR, true);
                ch.bind(new InetSocketAddress(InetAddress.getByAddress(new byte[]{0, 0, 0, 0}), 1900));
                ch.configureBlocking(true);
                boolean joined = false;
                for (String n : new String[]{"wlan0", "eth0"}) {
                    try {
                        NetworkInterface ni = NetworkInterface.getByName(n);
                        if (ni != null && ni.isUp()) {
                            try { ch.join(group, ni); joined = true; } catch (Throwable ignore) {}
                        }
                    } catch (Throwable ignore) {}
                }
                if (!joined) { try { ch.join(group, null); } catch (Throwable ignore) {} }
                ssdpChannel = ch;
                ssdpDs = ch.socket();
                ssdpDs.setSoTimeout(1000);
                ssdpReady = true;
            } catch (Throwable t) {
                try {
                    MulticastSocket ms = new MulticastSocket(null);
                    ms.setReuseAddress(true);
                    ms.bind(new InetSocketAddress(group, 1900));
                    ms.joinGroup(group);
                    ms.setSoTimeout(1000);
                    ssdpSocket = ms;
                    ssdpReady = true;
                } catch (Throwable ignore) {}
            }
            if (!ssdpReady) throw new IOException("ssdp socket failed");
            try {
                ssdpSendSocket = new DatagramSocket();
                android.util.Log.d("DlnaSSDP", "send socket local=" + ssdpSendSocket.getLocalSocketAddress());
            } catch (Throwable e) {
                android.util.Log.e("DlnaSSDP", "send socket fail", e);
            }

            ssdpThread = new Thread(this::ssdpLoop, "dlna-ssdp");
            ssdpThread.start();
            httpThread = new Thread(this::httpLoop, "dlna-http");
            httpThread.start();
            notifyThread = new Thread(this::notifyLoop, "dlna-notify");
            notifyThread.start();

            CastPlayerActivity.onCompleteListener = () -> {
                if (running) {
                    transportState = "STOPPED";
                    notifyChanged();
                }
            };
            return true;
        } catch (Throwable t) {
            running = false;
            try { if (httpServer != null) httpServer.close(); } catch (Throwable ignore) {}
            try { if (ssdpSocket != null) ssdpSocket.close(); } catch (Throwable ignore) {}
            return false;
        }
    }

    public synchronized void stop() {
        if (!running) return;
        running = false;
        try { if (ssdpSocket != null || ssdpDs != null) { try { sendByeBye(); } catch (Throwable ignore) {} } } catch (Throwable ignore) {}
        try { if (ssdpSocket != null) ssdpSocket.close(); } catch (Throwable ignore) {}
        try { if (ssdpSend != null) ssdpSend.close(); } catch (Throwable ignore) {}
        try { if (ssdpSendSocket != null) ssdpSendSocket.close(); } catch (Throwable ignore) {}
        try { if (ssdpChannel != null) ssdpChannel.close(); } catch (Throwable ignore) {}
        try { if (ssdpDs != null) ssdpDs.close(); } catch (Throwable ignore) {}
        try { if (httpServer != null) httpServer.close(); } catch (Throwable ignore) {}
        try { if (mlock != null) mlock.release(); } catch (Throwable ignore) {}
        transportState = "NO_MEDIA_PRESENT";
        currentUri = ""; currentTitle = ""; currentArt = ""; currentArtist = ""; currentAlbum = "";
        notifyChanged();
    }

    private void notifyChanged() {
        if (listener != null) main.post(() -> { if (listener != null) listener.onDlnaChanged(); });
    }

    private String locationUrl() {
        String ip = getLocalIp();
        return "http://" + ip + ":" + port + "/dd.xml";
    }

    static String getLocalIp() {
        try {
            // Prefer eth0: the box's outbound route (to the phone) uses eth0, and the phone's
            // cast stream endpoint only serves the renderer IP it was given (the advertised IP
            // must equal the source IP of our streaming HTTP connection).
            String[] pref = {"eth0", "wlan0"};
            for (String name : pref) {
                NetworkInterface ni = NetworkInterface.getByName(name);
                if (ni != null && ni.isUp()) {
                    Enumeration<InetAddress> en = ni.getInetAddresses();
                    while (en.hasMoreElements()) {
                        InetAddress a = en.nextElement();
                        if (a instanceof Inet4Address && !a.isLoopbackAddress()) return a.getHostAddress();
                    }
                }
            }
            Enumeration<NetworkInterface> nis = NetworkInterface.getNetworkInterfaces();
            while (nis != null && nis.hasMoreElements()) {
                NetworkInterface ni = nis.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                Enumeration<InetAddress> en = ni.getInetAddresses();
                while (en.hasMoreElements()) {
                    InetAddress a = en.nextElement();
                    if (a instanceof Inet4Address && !a.isLoopbackAddress() && a.isSiteLocalAddress()) return a.getHostAddress();
                }
            }
        } catch (Throwable ignore) {}
        return "127.0.0.1";
    }

    // ===================== SSDP =====================

    private void ssdpLoop() {
        byte[] buf = new byte[8192];
        while (running) {
            try {
                String msg = null;
                InetAddress srcAddr = null;
                int srcPort = 0;
                if (ssdpChannel != null) {
                    ByteBuffer bb = ByteBuffer.allocate(8192);
                    SocketAddress sa = ssdpChannel.receive(bb);
                    if (sa instanceof InetSocketAddress) {
                        InetSocketAddress isa = (InetSocketAddress) sa;
                        srcAddr = isa.getAddress(); srcPort = isa.getPort();
                    }
                    bb.flip();
                    byte[] data = new byte[bb.remaining()];
                    bb.get(data);
                    msg = new String(data, "UTF-8");
                } else {
                    DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                    ssdpSocket.receive(pkt);
                    srcAddr = pkt.getAddress(); srcPort = pkt.getPort();
                    msg = new String(pkt.getData(), pkt.getOffset(), pkt.getLength(), "UTF-8");
                }
                android.util.Log.d("DlnaSSDP", "recv from " + srcAddr + ":" + srcPort + " len=" + (msg == null ? 0 : msg.length()) + " head=" + (msg == null ? "" : msg.substring(0, Math.min(30, msg.length())).replace("\n", " ")));
                if (msg.startsWith("M-SEARCH")) {
                    String st = header(msg, "ST");
                    if (st == null) st = "ssdp:all";
                    st = st.trim();
                    String man = header(msg, "MAN");
                    if (man != null && !man.contains("ssdp:discover")) continue;
                    String mx = header(msg, "MX");
                    int wait = 100;
                    try { wait = Math.min(800, Math.max(50, Integer.parseInt(mx.trim()) * 60)); } catch (Throwable ignore) {}
                    List<String> respondSts = new ArrayList<>();
                    if ("ssdp:all".equalsIgnoreCase(st)) {
                        respondSts.add("upnp:rootdevice");
                        respondSts.add(DEVICE_TYPE);
                        respondSts.add(uuid);
                        respondSts.add(AVT);
                        respondSts.add(RC);
                        respondSts.add(CM);
                    } else if ("upnp:rootdevice".equalsIgnoreCase(st) || DEVICE_TYPE.equalsIgnoreCase(st) ||
                            st.equalsIgnoreCase(uuid) || AVT.equalsIgnoreCase(st) || RC.equalsIgnoreCase(st) || CM.equalsIgnoreCase(st)) {
                        respondSts.add(st);
                    }
                    android.util.Log.d("DlnaSSDP", "M-SEARCH ST=" + st + " -> " + respondSts);
                    final InetAddress addr = srcAddr;
                    final int dport = srcPort;
                    if (!respondSts.isEmpty()) {
                        try { Thread.sleep(wait); } catch (InterruptedException ignore) {}
                        for (String rst : respondSts) sendSsdpResponse(addr, dport, rst);
                    }
                }
            } catch (IOException e) {
                android.util.Log.d("DlnaSSDP", "io " + e);
            } catch (Throwable e) {
                android.util.Log.e("DlnaSSDP", "err", e);
            }
        }
    }

    private String header(String msg, String key) {
        for (String line : msg.split("\r?\n")) {
            int idx = line.indexOf(':');
            if (idx > 0 && line.substring(0, idx).trim().equalsIgnoreCase(key)) return line.substring(idx + 1).trim();
        }
        return null;
    }

    private void sendSsdpResponse(InetAddress addr, int dport, String st) {
        try {
            if (!running) return;
            String usn;
            if ("upnp:rootdevice".equals(st)) usn = uuid + "::upnp:rootdevice";
            else if (uuid.equals(st)) usn = uuid;
            else usn = uuid + "::" + st;
            String date = rfc1123();
            String resp = "HTTP/1.1 200 OK\r\n" +
                    "CACHE-CONTROL: max-age=1800\r\n" +
                    "DATE: " + date + "\r\n" +
                    "EXT:\r\n" +
                    "LOCATION: " + locationUrl() + "\r\n" +
                    "SERVER: Android/9 UPnP/1.0 TVBoxDLNA/1.0\r\n" +
                    "ST: " + st + "\r\n" +
                    "USN: " + usn + "\r\n" +
                    "BOOTID.UPNP.ORG: 1\r\n" +
                    "CONFIGID.UPNP.ORG: 1\r\n" +
                    "\r\n";
            byte[] data = resp.getBytes("UTF-8");
            if (ssdpSendSocket != null) {
                ssdpSendSocket.send(new DatagramPacket(data, data.length, addr, dport));
                android.util.Log.d("DlnaSSDP", "send reply st=" + st + " to " + addr + ":" + dport + " via " + ssdpSendSocket.getLocalSocketAddress());
            } else if (ssdpChannel != null) ssdpChannel.send(ByteBuffer.wrap(data), new InetSocketAddress(addr, dport));
            else ssdpSocket.send(new DatagramPacket(data, data.length, addr, dport));
        } catch (Throwable e) { android.util.Log.e("DlnaSSDP", "notify err", e); }
    }

    private void sendAlive() {
        sendNotify("ssdp:alive");
    }

    private void sendByeBye() {
        sendNotify("ssdp:byebye");
    }

    private void sendNotify(String nts) {
        try {
            InetAddress group = InetAddress.getByName("239.255.255.250");
            String[][] types = {{"upnp:rootdevice", uuid + "::upnp:rootdevice"}, {DEVICE_TYPE, uuid + "::" + DEVICE_TYPE},
                    {uuid, uuid}, {AVT, uuid + "::" + AVT}, {RC, uuid + "::" + RC}, {CM, uuid + "::" + CM}};
            for (String[] t : types) {
                String msg;
                if ("ssdp:alive".equals(nts)) {
                    msg = "NOTIFY * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nCACHE-CONTROL: max-age=1800\r\n" +
                            "LOCATION: " + locationUrl() + "\r\nNT: " + t[0] + "\r\nNTS: ssdp:alive\r\n" +
                            "SERVER: Android/9 UPnP/1.0 TVBoxDLNA/1.0\r\nUSN: " + t[1] + "\r\nBOOTID.UPNP.ORG: 1\r\n\r\n";
                } else {
                    msg = "NOTIFY * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nNT: " + t[0] + "\r\nNTS: ssdp:byebye\r\nUSN: " + t[1] + "\r\n\r\n";
                }
                byte[] data = msg.getBytes("UTF-8");
                if (ssdpSendSocket != null) ssdpSendSocket.send(new DatagramPacket(data, data.length, group, 1900));
                else if (ssdpChannel != null) ssdpChannel.send(ByteBuffer.wrap(data), new InetSocketAddress(group, 1900));
                else ssdpSocket.send(new DatagramPacket(data, data.length, group, 1900));
            }
        } catch (Throwable ignore) {}
    }

    private void notifyLoop() {
        try { sendAlive(); } catch (Throwable ignore) {}
        while (running) {
            try {
                for (int i = 0; i < 15 && running; i++) Thread.sleep(1000);
                if (running) sendAlive();
            } catch (Throwable ignore) {}
        }
    }

    // ===================== HTTP =====================

    private void httpLoop() {
        while (running) {
            try {
                Socket s = httpServer.accept();
                new Thread(() -> handleHttp(s), "dlna-http-req").start();
            } catch (Throwable ignore) {
                if (!running) break;
            }
        }
    }

    private void handleHttp(Socket s) {
        try {
            s.setSoTimeout(8000);
            InputStream in = s.getInputStream();
            OutputStream out = s.getOutputStream();
            StringBuilder sb = new StringBuilder();
            int b, last4 = 0, crlf = 0;
            // read request line + headers
            while ((b = in.read()) != -1) {
                sb.append((char) b);
                if (b == '\n') {
                    String cur = sb.toString();
                    if (cur.endsWith("\r\n\r\n") || cur.endsWith("\n\n")) break;
                }
                if (sb.length() > 32768) break;
            }
            String head = sb.toString();
            String[] lines = head.split("\r?\n");
            if (lines.length == 0) { s.close(); return; }
            String[] rl = lines[0].split(" ");
            if (rl.length < 2) { s.close(); return; }
            String method = rl[0].trim().toUpperCase(Locale.US);
            String path = rl[1].trim();
            Map<String, String> headers = new HashMap<>();
            for (int i = 1; i < lines.length; i++) {
                int idx = lines[i].indexOf(':');
                if (idx > 0) headers.put(lines[i].substring(0, idx).trim().toLowerCase(Locale.US), lines[i].substring(idx + 1).trim());
            }
            int clen = 0;
            try { clen = Integer.parseInt(headers.getOrDefault("content-length", "0")); } catch (Throwable ignore) {}
            byte[] bodyBytes = new byte[Math.max(0, Math.min(clen, 1024 * 1024))];
            int read = 0;
            while (read < bodyBytes.length) {
                int r = in.read(bodyBytes, read, bodyBytes.length - read);
                if (r <= 0) break;
                read += r;
            }
            String body = new String(bodyBytes, 0, read, "UTF-8");
            String host = headers.getOrDefault("host", getLocalIp());
            lastClient = host;
            android.util.Log.d("DlnaHttp", method + " " + path + " from " + s.getInetAddress() + " clen=" + clen);

            if (path.startsWith("/dd.xml")) {
                respond(out, 200, "text/xml; charset=utf-8", deviceXml(), headers);
            } else if (path.startsWith("/scpd/AVTransport")) {
                respond(out, 200, "text/xml; charset=utf-8", scpdAvt(), headers);
            } else if (path.startsWith("/scpd/RenderingControl")) {
                respond(out, 200, "text/xml; charset=utf-8", scpdRc(), headers);
            } else if (path.startsWith("/scpd/ConnectionManager")) {
                respond(out, 200, "text/xml; charset=utf-8", scpdCm(), headers);
            } else if (method.equals("SUBSCRIBE")) {
                String resp = "HTTP/1.1 200 OK\r\n" +
                        "SID: uuid:" + java.util.UUID.randomUUID() + "\r\n" +
                        "TIMEOUT: Second-1800\r\n" +
                        "SERVER: Android/9 UPnP/1.0 TVBoxDLNA/1.0\r\n" +
                        "DATE: " + rfc1123() + "\r\n" +
                        "CONTENT-LENGTH: 0\r\n\r\n";
                out.write(resp.getBytes("UTF-8"));
                out.flush();
                s.close();
                return;
            } else if (method.equals("UNSUBSCRIBE")) {
                respond(out, 200, "text/plain", "", headers);
            } else if (method.equals("POST") && path.startsWith("/upnp/control/")) {
                handleControl(path, headers, body, out);
            } else {
                respond(out, 404, "text/plain; charset=utf-8", "not found", headers);
            }
            try { s.close(); } catch (Throwable ignore) {}
        } catch (Throwable e) {
            android.util.Log.e("DlnaHttp", "handleHttp err", e);
            try { s.close(); } catch (Throwable ignore2) {}
        }
    }

    private void respond(OutputStream out, int code, String type, String body, Map<String, String> reqHeaders) throws IOException {
        byte[] b = body == null ? new byte[0] : body.getBytes("UTF-8");
        String status = code == 200 ? "200 OK" : (code == 404 ? "404 Not Found" : "500 Internal Server Error");
        String h = "HTTP/1.1 " + status + "\r\n" +
                "Content-Type: " + type + "\r\n" +
                "Content-Length: " + b.length + "\r\n" +
                "Server: Android/9 UPnP/1.0 TVBoxDLNA/1.0\r\n" +
                "Date: " + rfc1123() + "\r\n" +
                "EXT:\r\n" +
                "Connection: close\r\n\r\n";
        out.write(h.getBytes("UTF-8"));
        out.write(b);
        out.flush();
    }

    private static String rfc1123() {
        SimpleDateFormat f = new SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US);
        f.setTimeZone(TimeZone.getTimeZone("GMT"));
        return f.format(new Date());
    }

    // ===================== XML descriptions =====================

    private String deviceXml() {
        String ip = getLocalIp();
        return "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n" +
                "<root xmlns=\"urn:schemas-upnp-org:device-1-0\" xmlns:dlna=\"urn:schemas-dlna-org:device-1-0\">" +
                "<specVersion><major>1</major><minor>0</minor></specVersion>" +
                "<device>" +
                "<deviceType>" + DEVICE_TYPE + "</deviceType>" +
                "<friendlyName>" + xmlEsc(friendlyName) + "</friendlyName>" +
                "<manufacturer>TVBox</manufacturer>" +
                "<manufacturerURL>http://www.tvbox.local/</manufacturerURL>" +
                "<modelDescription>TV Settings Media Renderer</modelDescription>" +
                "<modelName>TVBox DLNA Renderer</modelName>" +
                "<modelNumber>1.0</modelNumber>" +
                "<serialNumber>0001</serialNumber>" +
                "<UDN>" + uuid + "</UDN>" +
                "<dlna:X_DLNADOC>DMR-1.50</dlna:X_DLNADOC>" +
                "<serviceList>" +
                "<service><serviceType>" + AVT + "</serviceType><serviceId>urn:upnp-org:serviceId:AVTransport</serviceId>" +
                "<SCPDURL>/scpd/AVTransport.xml</SCPDURL><controlURL>/upnp/control/AVTransport</controlURL><eventSubURL>/upnp/event/AVTransport</eventSubURL></service>" +
                "<service><serviceType>" + RC + "</serviceType><serviceId>urn:upnp-org:serviceId:RenderingControl</serviceId>" +
                "<SCPDURL>/scpd/RenderingControl.xml</SCPDURL><controlURL>/upnp/control/RenderingControl</controlURL><eventSubURL>/upnp/event/RenderingControl</eventSubURL></service>" +
                "<service><serviceType>" + CM + "</serviceType><serviceId>urn:upnp-org:serviceId:ConnectionManager</serviceId>" +
                "<SCPDURL>/scpd/ConnectionManager.xml</SCPDURL><controlURL>/upnp/control/ConnectionManager</controlURL><eventSubURL>/upnp/event/ConnectionManager</eventSubURL></service>" +
                "</serviceList>" +
                "</device></root>";
    }

    static String xmlEsc(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&apos;");
    }

    static String xmlUnesc(String s) {
        if (s == null) return "";
        String r = s;
        for (int i = 0; i < 3; i++) {
            r = r.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&amp;", "&");
            r = decodeNumericEntities(r);
        }
        return r;
    }

    /** Decode XML/HTML numeric character references such as &#21322; or &#x534A; (used by many DLNA senders). */
    static String decodeNumericEntities(String s) {
        if (s == null || s.indexOf("&#") < 0) return s;
        try {
            Matcher m = Pattern.compile("&#(?:[xX]([0-9a-fA-F]{1,6})|([0-9]{1,7}));").matcher(s);
            StringBuffer sb = new StringBuffer();
            boolean changed = false;
            while (m.find()) {
                try {
                    int cp = m.group(1) != null ? Integer.parseInt(m.group(1), 16) : Integer.parseInt(m.group(2));
                    if (Character.isValidCodePoint(cp) && !(cp >= 0xD800 && cp <= 0xDFFF) && cp > 0 && cp <= 0x10FFFF) {
                        m.appendReplacement(sb, Matcher.quoteReplacement(new String(Character.toChars(cp))));
                        changed = true;
                    }
                } catch (Throwable ignore) {}
            }
            if (!changed) return s;
            m.appendTail(sb);
            return sb.toString();
        } catch (Throwable ignore) {
            return s;
        }
    }

    private String arg(String name, String dir, String related) {
        return "<argument><name>" + name + "</name><direction>" + dir + "</direction><relatedStateVariable>" + related + "</relatedStateVariable></argument>";
    }

    private String act(String name, String... args) {
        StringBuilder sb = new StringBuilder("<action><name>" + name + "</name>");
        if (args.length > 0) {
            sb.append("<argumentList>");
            for (int i = 0; i + 2 < args.length; i += 3) sb.append(arg(args[i], args[i + 1], args[i + 2]));
            sb.append("</argumentList>");
        }
        return sb.append("</action>").toString();
    }

    private String stateVar(String name, String type, boolean evented) {
        return "<stateVariable sendEvents=\"" + (evented ? "yes" : "no") + "\"><name>" + name + "</name><dataType>" + type + "</dataType></stateVariable>";
    }

    private String scpdWrap(String actions, String vars) {
        return "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n" +
                "<scpd xmlns=\"urn:schemas-upnp-org:service-1-0\">" +
                "<specVersion><major>1</major><minor>0</minor></specVersion>" +
                "<actionList>" + actions + "</actionList>" +
                "<serviceStateTable>" + vars + "</serviceStateTable></scpd>";
    }

    private String scpdAvt() {
        String a = "";
        a += act("SetAVTransportURI", "InstanceID", "in", "A_ARG_TYPE_InstanceID", "CurrentURI", "in", "AVTransportURI", "CurrentURIMetaData", "in", "AVTransportURIMetaData");
        a += act("SetNextAVTransportURI", "InstanceID", "in", "A_ARG_TYPE_InstanceID", "NextURI", "in", "NextAVTransportURI", "NextURIMetaData", "in", "NextAVTransportURIMetaData");
        a += act("GetMediaInfo", "InstanceID", "in", "A_ARG_TYPE_InstanceID", "NrTracks", "out", "NumberOfTracks", "MediaDuration", "out", "CurrentMediaDuration", "CurrentURI", "out", "AVTransportURI", "CurrentURIMetaData", "out", "AVTransportURIMetaData", "NextURI", "out", "NextAVTransportURI", "NextURIMetaData", "out", "NextAVTransportURIMetaData", "PlayMedium", "out", "PlaybackStorageMedium", "RecordMedium", "out", "RecordStorageMedium", "WriteStatus", "out", "RecordMediumWriteStatus");
        a += act("GetTransportInfo", "InstanceID", "in", "A_ARG_TYPE_InstanceID", "CurrentTransportState", "out", "TransportState", "CurrentTransportStatus", "out", "TransportStatus", "CurrentSpeed", "out", "TransportPlaySpeed");
        a += act("GetPositionInfo", "InstanceID", "in", "A_ARG_TYPE_InstanceID", "Track", "out", "CurrentTrack", "TrackDuration", "out", "CurrentTrackDuration", "TrackMetaData", "out", "CurrentTrackMetaData", "TrackURI", "out", "CurrentTrackURI", "RelTime", "out", "RelativeTimePosition", "AbsTime", "out", "AbsoluteTimePosition", "RelCount", "out", "RelativeCounterPosition", "AbsCount", "out", "AbsoluteCounterPosition");
        a += act("GetDeviceCapabilities", "InstanceID", "in", "A_ARG_TYPE_InstanceID", "PlayMedia", "out", "PossiblePlaybackStorageMedia", "RecMedia", "out", "PossibleRecordStorageMedia", "RecQualityModes", "out", "PossibleRecordQualityModes");
        a += act("GetTransportSettings", "InstanceID", "in", "A_ARG_TYPE_InstanceID", "PlayMode", "out", "CurrentPlayMode", "RecQualityMode", "out", "CurrentRecordQualityMode");
        a += act("Stop", "InstanceID", "in", "A_ARG_TYPE_InstanceID");
        a += act("Play", "InstanceID", "in", "A_ARG_TYPE_InstanceID", "Speed", "in", "TransportPlaySpeed");
        a += act("Pause", "InstanceID", "in", "A_ARG_TYPE_InstanceID");
        a += act("Seek", "InstanceID", "in", "A_ARG_TYPE_InstanceID", "Unit", "in", "A_ARG_TYPE_SeekMode", "Target", "in", "A_ARG_TYPE_SeekTarget");
        a += act("Next", "InstanceID", "in", "A_ARG_TYPE_InstanceID");
        a += act("Previous", "InstanceID", "in", "A_ARG_TYPE_InstanceID");
        a += act("GetCurrentTransportActions", "InstanceID", "in", "A_ARG_TYPE_InstanceID", "Actions", "out", "CurrentTransportActions");
        String v = "";
        v += stateVar("TransportState", "string", true);
        v += stateVar("TransportStatus", "string", true);
        v += stateVar("PlaybackStorageMedium", "string", true);
        v += stateVar("RecordStorageMedium", "string", true);
        v += stateVar("PossiblePlaybackStorageMedia", "string", false);
        v += stateVar("PossibleRecordStorageMedia", "string", false);
        v += stateVar("CurrentPlayMode", "string", true);
        v += stateVar("TransportPlaySpeed", "string", true);
        v += stateVar("RecordMediumWriteStatus", "string", true);
        v += stateVar("CurrentRecordQualityMode", "string", true);
        v += stateVar("PossibleRecordQualityModes", "string", false);
        v += stateVar("NumberOfTracks", "ui4", true);
        v += stateVar("CurrentTrack", "ui4", true);
        v += stateVar("CurrentTrackDuration", "string", true);
        v += stateVar("CurrentMediaDuration", "string", true);
        v += stateVar("CurrentTrackMetaData", "string", true);
        v += stateVar("CurrentTrackURI", "string", true);
        v += stateVar("AVTransportURI", "string", true);
        v += stateVar("AVTransportURIMetaData", "string", true);
        v += stateVar("NextAVTransportURI", "string", true);
        v += stateVar("NextAVTransportURIMetaData", "string", true);
        v += stateVar("CurrentTransportActions", "string", true);
        v += stateVar("RelativeTimePosition", "string", true);
        v += stateVar("AbsoluteTimePosition", "string", true);
        v += stateVar("RelativeCounterPosition", "i4", true);
        v += stateVar("AbsoluteCounterPosition", "i4", true);
        v += stateVar("A_ARG_TYPE_InstanceID", "ui4", false);
        v += stateVar("A_ARG_TYPE_SeekMode", "string", false);
        v += stateVar("A_ARG_TYPE_SeekTarget", "string", false);
        return scpdWrap(a, v);
    }

    private String scpdRc() {
        String a = "";
        a += act("ListPresets", "InstanceID", "in", "A_ARG_TYPE_InstanceID", "CurrentPresetNameList", "out", "PresetNameList");
        a += act("SelectPreset", "InstanceID", "in", "A_ARG_TYPE_InstanceID", "PresetName", "in", "A_ARG_TYPE_PresetName");
        a += act("GetMute", "InstanceID", "in", "A_ARG_TYPE_InstanceID", "Channel", "in", "A_ARG_TYPE_Channel", "CurrentMute", "out", "Mute");
        a += act("SetMute", "InstanceID", "in", "A_ARG_TYPE_InstanceID", "Channel", "in", "A_ARG_TYPE_Channel", "DesiredMute", "in", "Mute");
        a += act("GetVolume", "InstanceID", "in", "A_ARG_TYPE_InstanceID", "Channel", "in", "A_ARG_TYPE_Channel", "CurrentVolume", "out", "Volume");
        a += act("SetVolume", "InstanceID", "in", "A_ARG_TYPE_InstanceID", "Channel", "in", "A_ARG_TYPE_Channel", "DesiredVolume", "in", "Volume");
        String v = "";
        v += stateVar("PresetNameList", "string", true);
        v += stateVar("Mute", "boolean", true);
        v += stateVar("Volume", "ui2", true);
        v += stateVar("A_ARG_TYPE_Channel", "string", false);
        v += stateVar("A_ARG_TYPE_InstanceID", "ui4", false);
        v += stateVar("A_ARG_TYPE_PresetName", "string", false);
        return scpdWrap(a, v);
    }

    private String scpdCm() {
        String a = "";
        a += act("GetProtocolInfo", "Source", "out", "SourceProtocolInfo", "Sink", "out", "SinkProtocolInfo");
        a += act("GetCurrentConnectionIDs", "ConnectionIDs", "out", "CurrentConnectionIDs");
        a += act("GetCurrentConnectionInfo", "ConnectionID", "in", "A_ARG_TYPE_ConnectionID", "RcsID", "out", "A_ARG_TYPE_RcsID", "AVTransportID", "out", "A_ARG_TYPE_AVTransportID", "ProtocolInfo", "out", "A_ARG_TYPE_ProtocolInfo", "PeerConnectionManager", "out", "A_ARG_TYPE_ConnectionManager", "PeerConnectionID", "out", "A_ARG_TYPE_ConnectionID", "Direction", "out", "A_ARG_TYPE_Direction", "Status", "out", "A_ARG_TYPE_ConnectionStatus");
        String v = "";
        v += stateVar("SourceProtocolInfo", "string", true);
        v += stateVar("SinkProtocolInfo", "string", true);
        v += stateVar("CurrentConnectionIDs", "string", true);
        v += stateVar("A_ARG_TYPE_ConnectionStatus", "string", false);
        v += stateVar("A_ARG_TYPE_ConnectionManager", "string", false);
        v += stateVar("A_ARG_TYPE_Direction", "string", false);
        v += stateVar("A_ARG_TYPE_ProtocolInfo", "string", false);
        v += stateVar("A_ARG_TYPE_ConnectionID", "i4", false);
        v += stateVar("A_ARG_TYPE_AVTransportID", "i4", false);
        v += stateVar("A_ARG_TYPE_RcsID", "i4", false);
        return scpdWrap(a, v);
    }

    // ===================== SOAP control =====================

    private static String tag(String xml, String name) {
        if (xml == null) return "";
        try {
            Pattern p = Pattern.compile("<(?:[A-Za-z0-9_-]+:)?" + Pattern.quote(name) + "\\b[^>]*>(.*?)</(?:[A-Za-z0-9_-]+:)?" + Pattern.quote(name) + ">", Pattern.DOTALL);
            Matcher m = p.matcher(xml);
            if (m.find()) return xmlUnesc(m.group(1)).trim();
        } catch (Throwable ignore) {}
        return "";
    }

    private static String attr(String xml, String element, String attrName) {
        if (xml == null) return "";
        try {
            Pattern p = Pattern.compile("<(?:[A-Za-z0-9_-]+:)?" + Pattern.quote(element) + "\\b[^>]*\\b" + Pattern.quote(attrName) + "=\"([^\"]*)\"", Pattern.DOTALL);
            Matcher m = p.matcher(xml);
            if (m.find()) return xmlUnesc(m.group(1)).trim();
        } catch (Throwable ignore) {}
        return "";
    }

    private void handleControl(String path, Map<String, String> headers, String body, OutputStream out) throws IOException {
        String sa = headers.getOrDefault("soapaction", "");
        if (sa.isEmpty()) sa = headers.getOrDefault("SOAPACTION", "");
        sa = sa.replace("\"", "").trim();
        String service = AVT, action = "";
        int hash = sa.indexOf('#');
        if (hash >= 0) { service = sa.substring(0, hash); action = sa.substring(hash + 1); }
        if (service.isEmpty()) {
            if (path.contains("RenderingControl")) service = RC;
            else if (path.contains("ConnectionManager")) service = CM;
        }
        String instance = tag(body, "InstanceID");
        if (instance.isEmpty()) instance = "0";
        try {
            if (service.equalsIgnoreCase(AVT) || path.contains("AVTransport")) {
                String res = handleAvt(action, body, out);
                if (res != null) respondSoap(out, AVT, action, res);
            } else if (service.equalsIgnoreCase(RC) || path.contains("RenderingControl")) {
                String res = handleRc(action, body, out);
                if (res != null) respondSoap(out, RC, action, res);
            } else if (service.equalsIgnoreCase(CM) || path.contains("ConnectionManager")) {
                String res = handleCm(action, body, out);
                if (res != null) respondSoap(out, CM, action, res);
            } else {
                respondSoapError(out, 401, "Invalid Action");
            }
        } catch (Throwable t) {
            respondSoapError(out, 501, "Action Failed");
        }
    }

    private String handleAvt(String action, String body, OutputStream out) throws IOException {
        android.util.Log.d("DlnaHttp", "AVT action=" + action);
        switch (action) {
            case "SetAVTransportURI": {
                String uri = tag(body, "CurrentURI");
                String meta = tag(body, "CurrentURIMetaData");
                synchronized (httpLock) {
                    currentUri = uri == null ? "" : uri;
                    currentMeta = meta == null ? "" : meta;
                    parseMeta(currentUri, currentMeta);
                    transportState = currentUri.isEmpty() ? "NO_MEDIA_PRESENT" : "STOPPED";
                }
                if (!currentUri.isEmpty()) {
                    final String fUri = currentUri, fTitle = currentTitle, fMime = currentMime, fKind = currentKind, fArt = currentArt,
                            fArtist = currentArtist, fAlbum = currentAlbum;
                    main.post(() -> {
                        try { CastPlayerActivity.launch(ctx, fUri, fTitle, fMime, fKind, fArt, fArtist, fAlbum); } catch (Throwable ignore) {}
                    });
                }
                notifyChanged();
                return "";
            }
            case "SetNextAVTransportURI":
                return "";
            case "Play": {
                if (currentUri.isEmpty()) { respondSoapError(out, 701, "Transition not available"); return null; }
                transportState = "PLAYING";
                main.post(CastPlayerActivity::play);
                notifyChanged();
                return "";
            }
            case "Pause": {
                if (currentUri.isEmpty()) { respondSoapError(out, 701, "Transition not available"); return null; }
                transportState = "PAUSED_PLAYBACK";
                main.post(CastPlayerActivity::pause);
                notifyChanged();
                return "";
            }
            case "Stop": {
                transportState = currentUri.isEmpty() ? "NO_MEDIA_PRESENT" : "STOPPED";
                main.post(CastPlayerActivity::stop);
                notifyChanged();
                return "";
            }
            case "Seek": {
                String target = tag(body, "Target");
                int ms = parseTime(target);
                main.post(() -> CastPlayerActivity.seekTo(ms));
                return "";
            }
            case "Next":
            case "Previous":
                return "";
            case "GetMediaInfo": {
                int dur = CastPlayerActivity.getDuration();
                return "<NrTracks>" + (currentUri.isEmpty() ? 0 : 1) + "</NrTracks>" +
                        "<MediaDuration>" + fmtHms(dur) + "</MediaDuration>" +
                        "<CurrentURI>" + xmlEsc(currentUri) + "</CurrentURI>" +
                        "<CurrentURIMetaData>" + xmlEsc(currentMeta) + "</CurrentURIMetaData>" +
                        "<NextURI></NextURI><NextURIMetaData></NextURIMetaData>" +
                        "<PlayMedium>NETWORK</PlayMedium><RecordMedium>NOT_IMPLEMENTED</RecordMedium><WriteStatus>NOT_IMPLEMENTED</WriteStatus>";
            }
            case "GetTransportInfo": {
                return "<CurrentTransportState>" + transportState + "</CurrentTransportState>" +
                        "<CurrentTransportStatus>OK</CurrentTransportStatus><CurrentSpeed>1</CurrentSpeed>";
            }
            case "GetPositionInfo": {
                int pos = CastPlayerActivity.getPosition();
                int dur = CastPlayerActivity.getDuration();
                if ("STOPPED".equals(transportState) || "NO_MEDIA_PRESENT".equals(transportState)) { pos = 0; }
                return "<Track>1</Track><TrackDuration>" + fmtHms(dur) + "</TrackDuration>" +
                        "<TrackMetaData>" + xmlEsc(currentMeta) + "</TrackMetaData>" +
                        "<TrackURI>" + xmlEsc(currentUri) + "</TrackURI>" +
                        "<RelTime>" + fmtHms(pos) + "</RelTime><AbsTime>" + fmtHms(pos) + "</AbsTime>" +
                        "<RelCount>2147483647</RelCount><AbsCount>2147483647</AbsCount>";
            }
            case "GetDeviceCapabilities":
                return "<PlayMedia>NETWORK</PlayMedia><RecMedia>NOT_IMPLEMENTED</RecMedia><RecQualityModes>NOT_IMPLEMENTED</RecQualityModes>";
            case "GetTransportSettings":
                return "<PlayMode>NORMAL</PlayMode><RecQualityMode>NOT_IMPLEMENTED</RecQualityMode>";
            case "GetCurrentTransportActions":
                return "<Actions>Play,Stop,Pause,Seek</Actions>";
            case "SetPlayMode":
                return "";
            default:
                respondSoapError(out, 401, "Invalid Action");
                return null;
        }
    }

    private String handleRc(String action, String body, OutputStream out) throws IOException {
        switch (action) {
            case "GetVolume":
                return "<CurrentVolume>" + volume + "</CurrentVolume>";
            case "SetVolume": {
                String v = tag(body, "DesiredVolume");
                try { volume = Math.max(0, Math.min(100, Integer.parseInt(v.trim()))); } catch (Throwable ignore) {}
                main.post(() -> CastPlayerActivity.setVolume(volume / 100f, muted));
                return "";
            }
            case "GetMute":
                return "<CurrentMute>" + (muted ? 1 : 0) + "</CurrentMute>";
            case "SetMute": {
                String m = tag(body, "DesiredMute");
                muted = "1".equals(m.trim()) || "true".equalsIgnoreCase(m.trim());
                main.post(() -> CastPlayerActivity.setVolume(volume / 100f, muted));
                return "";
            }
            case "ListPresets":
                return "<CurrentPresetNameList>FactoryDefaults</CurrentPresetNameList>";
            case "SelectPreset":
                return "";
            default:
                respondSoapError(out, 401, "Invalid Action");
                return null;
        }
    }

    private String handleCm(String action, String body, OutputStream out) throws IOException {
        switch (action) {
            case "GetProtocolInfo": {
                String sink = "http-get:*:audio/mpeg:*,http-get:*:audio/mp4:*,http-get:*:audio/aac:*,http-get:*:audio/flac:*,http-get:*:audio/x-flac:*,http-get:*:audio/wav:*,http-get:*:audio/x-wav:*,http-get:*:audio/ogg:*,http-get:*:audio/l16:*,http-get:*:audio/x-ms-wma:*,http-get:*:video/mp4:*,http-get:*:video/x-matroska:*,http-get:*:video/mpeg:*,http-get:*:video/x-msvideo:*,http-get:*:video/quicktime:*,http-get:*:video/MP2T:*,http-get:*:application/vnd.apple.mpegurl:*,http-get:*:application/x-mpegURL:*,http-get:*:image/jpeg:*,http-get:*:image/png:*,http-get:*:image/gif:*,http-get:*:image/webp:*";
                return "<Source></Source><Sink>" + sink + "</Sink>";
            }
            case "GetCurrentConnectionIDs":
                return "<ConnectionIDs>0</ConnectionIDs>";
            case "GetCurrentConnectionInfo":
                return "<RcsID>0</RcsID><AVTransportID>0</AVTransportID><ProtocolInfo></ProtocolInfo>" +
                        "<PeerConnectionManager></PeerConnectionManager><PeerConnectionID>-1</PeerConnectionID>" +
                        "<Direction>Input</Direction><Status>OK</Status>";
            default:
                respondSoapError(out, 401, "Invalid Action");
                return null;
        }
    }

    private void respondSoap(OutputStream out, String serviceType, String action, String inner) throws IOException {
        String xml = "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n" +
                "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">" +
                "<s:Body><u:" + action + "Response xmlns:u=\"" + serviceType + "\">" + inner + "</u:" + action + "Response></s:Body></s:Envelope>";
        respond(out, 200, "text/xml; charset=utf-8", xml, new HashMap<>());
    }

    private void respondSoapError(OutputStream out, int code, String desc) throws IOException {
        String xml = "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n" +
                "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">" +
                "<s:Body><s:Fault><faultcode>s:Client</faultcode><faultstring>UPnPError</faultstring><detail>" +
                "<UPnPError xmlns=\"urn:schemas-upnp-org:control-1-0\"><errorCode>" + code + "</errorCode><errorDescription>" + xmlEsc(desc) + "</errorDescription></UPnPError>" +
                "</detail></s:Fault></s:Body></s:Envelope>";
        respond(out, 500, "text/xml; charset=utf-8", xml, new HashMap<>());
    }

    private void parseMeta(String uri, String metaXml) {
        String title = "";
        String upnpClass = "";
        String mime = "";
        String art = "";
        String artist = "";
        String album = "";
        try {
            if (metaXml != null && !metaXml.isEmpty()) {
                title = tag(metaXml, "title");
                upnpClass = tag(metaXml, "class");
                art = tag(metaXml, "albumArtURI");
                artist = tag(metaXml, "creator");
                if (artist.isEmpty()) artist = tag(metaXml, "artist");
                album = tag(metaXml, "album");
                if (art != null && !art.isEmpty()) {
                    try {
                        // resolve relative album-art URLs against the media URL
                        android.net.Uri base = android.net.Uri.parse(uri == null ? "" : uri);
                        android.net.Uri artU = android.net.Uri.parse(art);
                        if (artU.getScheme() == null && base.getScheme() != null) {
                            if (art.startsWith("/")) {
                                art = base.getScheme() + "://" + base.getEncodedAuthority() + art;
                            } else {
                                String p = base.getPath();
                                int slash = p == null ? -1 : p.lastIndexOf('/');
                                String dir = slash >= 0 ? p.substring(0, slash + 1) : "/";
                                art = base.getScheme() + "://" + base.getEncodedAuthority() + dir + art;
                            }
                        }
                    } catch (Throwable ignore) { art = ""; }
                }
                String resTag = "";
                Matcher m = Pattern.compile("<(?:[A-Za-z0-9_-]+:)?res\\b[^>]*>", Pattern.DOTALL).matcher(metaXml);
                if (m.find()) {
                    String tagStr = m.group();
                    Matcher pm = Pattern.compile("protocolInfo=\"([^\"]*)\"").matcher(tagStr);
                    if (pm.find()) {
                        String pi = pm.group(1);
                        String[] parts = pi.split(":");
                        if (parts.length >= 4) mime = parts[2];
                    }
                    String inner = m.group();
                    upnpClass = upnpClass;
                }
            }
        } catch (Throwable ignore) {}
        if (title.isEmpty()) {
            try {
                String p = android.net.Uri.parse(uri).getLastPathSegment();
                if (p != null) title = p;
            } catch (Throwable ignore) {}
        }
        if (title.isEmpty()) title = "未知媒体";
        String lowClass = upnpClass.toLowerCase(Locale.US);
        String lowMime = mime.toLowerCase(Locale.US);
        String path = uri == null ? "" : uri.toLowerCase(Locale.US);
        int q = path.indexOf('?');
        if (q >= 0) path = path.substring(0, q);
        String kind = "video";
        if (lowClass.contains("audio") || lowMime.startsWith("audio/") || extIn(path, ".mp3", ".flac", ".wav", ".m4a", ".aac", ".ogg", ".wma")) kind = "audio";
        else if (lowClass.contains("image") || lowMime.startsWith("image/") || extIn(path, ".jpg", ".jpeg", ".png", ".gif", ".bmp", ".webp")) kind = "image";
        if (mime.isEmpty()) {
            if (kind.equals("audio")) mime = "audio/mpeg";
            else if (kind.equals("image")) mime = "image/jpeg";
            else mime = "video/mp4";
        }
        currentTitle = title;
        currentMime = mime;
        currentKind = kind;
        currentArt = art == null ? "" : art;
        currentArtist = artist == null ? "" : artist;
        currentAlbum = album == null ? "" : album;
    }

    private static boolean extIn(String path, String... exts) {
        for (String e : exts) if (path.endsWith(e)) return true;
        return false;
    }

    private static int parseTime(String t) {
        if (t == null) return 0;
        try {
            String[] p = t.trim().split(":");
            if (p.length == 3) {
                int h = (int) Double.parseDouble(p[0]);
                int m = (int) Double.parseDouble(p[1]);
                double s = Double.parseDouble(p[2]);
                return (int) ((h * 3600 + m * 60 + s) * 1000);
            }
            if (p.length == 2) return (int) ((Integer.parseInt(p[0]) * 60 + Double.parseDouble(p[1])) * 1000);
            return (int) (Double.parseDouble(t) * 1000);
        } catch (Throwable ignore) { return 0; }
    }

    private static String fmtHms(int ms) {
        if (ms < 0) ms = 0;
        int s = ms / 1000;
        return String.format(Locale.US, "%02d:%02d:%02d", s / 3600, (s % 3600) / 60, s % 60);
    }
}
