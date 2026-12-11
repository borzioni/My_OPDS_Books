package dev.catalogshelf;

import android.util.Base64;
import android.util.Xml;
import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlPullParserException;
import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import android.net.InetAddresses;
import java.net.Proxy;
import java.net.UnknownHostException;
import java.net.InetAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import okhttp3.Call;
import okhttp3.Dns;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Response;

final class Opds {
    private static OkHttpClient.Builder clientBuilder() {
        return new OkHttpClient.Builder()
                .followRedirects(false)
                .followSslRedirects(false)
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS);
    }

    private static final class Clients {
        static final OkHttpClient DIRECT = clientBuilder().proxy(Proxy.NO_PROXY).build();
        // A system DNS lookup may continue after interruption. Bound its worker count as well.
        static final ThreadPoolExecutor RESOLVER = new ThreadPoolExecutor(0,4,30,TimeUnit.SECONDS,
                new SynchronousQueue<>(),job -> {
                    Thread thread = new Thread(job,"opds-dns");
                    thread.setDaemon(true);
                    return thread;
                });
    }

    static final class RequestException extends IOException {
        final int resource;
        final Object[] args;

        RequestException(int resource, Object... args) {
            this.resource = resource;
            this.args = args;
        }
    }

    private static final int XML_RECOVERY_LIMIT = 2 * 1024 * 1024;
    static final long MAX_XML_BYTES = 8L * 1024 * 1024;
    static final long XML_TIMEOUT_MS = 60_000;
    static final long DOWNLOAD_TIMEOUT_MS = 10 * 60_000;
    static final class Link {
        final String url, type, rel, title;
        Link(String url, String type, String rel, String title) {
            this.url = url;
            this.type = type;
            this.rel = rel;
            this.title = title;
        }
        boolean feed() { return type.contains("atom+xml"); }
        boolean facet() { return feed() && rel.endsWith("/facet"); }
        boolean navigation() {
            return feed() && !facet() && !"start".equals(rel) && !"next".equals(rel)
                    && !"search".equals(rel);
        }
        boolean externalPage() { return "text/html".equalsIgnoreCase(type.split(";",2)[0].trim()); }
        boolean acquisition() {
            return !feed() && (rel.contains("acquisition")
                    || (!externalPage() && ShelfActivity.format("",type) >= 0));
        }
    }

    static final class Entry {
        String id = "", title = "", summary = "", description = "", series = "", seriesNumber = "";
        boolean summaryIsText, descriptionIsText;
        final List<String> categories = new ArrayList<>();
        final List<String> authors = new ArrayList<>();
        final List<Link> links = new ArrayList<>();

        boolean hasBookDetails() {
            return authors.stream().anyMatch(author -> !author.isBlank()) || !series.isBlank()
                    || links.stream().anyMatch(link -> link.externalPage() && "alternate".equals(link.rel));
        }

        Link singleLink(java.util.function.Predicate<Link> matches) {
            Link result = null;
            for (Link link : links) {
                if (!matches.test(link)) continue;
                if (result != null && !result.url.equals(link.url)) return null;
                result = link;
            }
            return result;
        }
    }

    static final class Feed {
        String title = "";
        String icon = "";
        long responseBytes;
        final List<Entry> entries = new ArrayList<>();
        final List<Link> links = new ArrayList<>();
    }

    static URI address(String value) {
        URI uri = URI.create(value);
        if (!("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
                || uri.getHost() == null || uri.getUserInfo() != null) {
            throw new IllegalArgumentException();
        }
        return uri;
    }

    static final class Request {
        private Call call;
        volatile boolean cancelled;

        synchronized void attach(Call call) throws IOException {
            if (cancelled) throw new java.io.InterruptedIOException();
            this.call = call;
        }

        synchronized void cancel() {
            cancelled = true;
            if (call != null) call.cancel();
        }
    }

    static Response connect(String link, URI origin, String user, String password,
                            Request request, boolean local, boolean originOnly, long timeoutMs) throws IOException {
        URI current = address(link);
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        for (int redirects = 0; redirects < 8; redirects++) {
            if (deadline - System.nanoTime() <= 0) throw new java.net.SocketTimeoutException();
            boolean configured = origin != null && sameOrigin(current,origin);
            HttpUrl url = HttpUrl.get(current.toASCIIString());
            if (!configured && originOnly) throw new RequestException(R.string.error_catalog_search_origin);
            if (!configured && !url.isHttps()) throw new RequestException(R.string.error_catalog_destination);
            boolean localHop = configured && (local || explicitLocalAddress(origin));
            String host = url.host();
            List<InetAddress> addresses = checkedAddresses(host,localHop,deadline);
            if (deadline - System.nanoTime() <= 0) throw new java.net.SocketTimeoutException();
            // Supply the checked addresses directly to the transport. Do not resolve again.
            OkHttpClient client = Clients.DIRECT.newBuilder().dns(name -> {
                if (!host.equals(name)) throw new UnknownHostException();
                return addresses;
            }).build();
            okhttp3.Request.Builder outgoing = new okhttp3.Request.Builder().url(url);
            if (configured && !user.isEmpty()) {
                String token = Base64.encodeToString((user + ":" + password).getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
                outgoing.header("Authorization", "Basic " + token);
            }
            Call call = client.newCall(outgoing.build());
            call.timeout().deadlineNanoTime(deadline);
            if (request != null) request.attach(call);
            Response connection;
            try {
                connection = call.execute();
            } catch (java.io.InterruptedIOException interrupted) {
                if (deadline - System.nanoTime() <= 0) {
                    java.net.SocketTimeoutException timeout = new java.net.SocketTimeoutException();
                    timeout.initCause(interrupted);
                    throw timeout;
                }
                throw interrupted;
            }
            if (connection.isSuccessful()) return connection;
            try (Response rejected = connection) {
                int status = rejected.code();
                String location = rejected.header("Location");
                if (status < 300 || status >= 400 || location == null)
                    throw new RequestException(R.string.error_http,status);
                URI next = address(resolve(current,location).toString());
                if (isHttps(current) && !isHttps(next))
                    throw new RequestException(R.string.error_catalog_destination);
                current = next;
            }
        }
        throw new RequestException(R.string.error_redirects);
    }

    static boolean sameOrigin(URI a, URI b) {
        return a.getScheme().equalsIgnoreCase(b.getScheme()) && a.getHost().equalsIgnoreCase(b.getHost())
                && port(a) == port(b);
    }

    private static int port(URI uri) {
        return uri.getPort() >= 0 ? uri.getPort() : isHttps(uri) ? 443 : 80;
    }

    static boolean isHttps(URI uri) {
        return "https".equalsIgnoreCase(uri.getScheme());
    }

    static String originKey(URI uri) {
        return uri.getScheme().toLowerCase(java.util.Locale.ROOT) + "://"
                + uri.getHost().toLowerCase(java.util.Locale.ROOT) + ":" + port(uri);
    }

    private static List<InetAddress> checkedAddresses(String host,boolean local,long deadline) throws IOException {
        List<InetAddress> addresses;
        // OkHttp bypasses Dns for numeric-looking hosts. Reject ambiguous forms before connection.
        if (host.indexOf(':') >= 0 || host.matches("[0-9.]+")) {
            if (!InetAddresses.isNumericAddress(host)) throw new RequestException(R.string.error_catalog_destination);
            addresses = List.of(InetAddresses.parseNumericAddress(host));
        } else {
            Future<List<InetAddress>> lookup;
            try {
                lookup = Clients.RESOLVER.submit(() -> Dns.SYSTEM.lookup(host));
            } catch (RejectedExecutionException busy) {
                throw new java.net.SocketTimeoutException();
            }
            try {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) throw new TimeoutException();
                addresses = lookup.get(remaining,TimeUnit.NANOSECONDS);
            } catch (TimeoutException exhausted) {
                throw new java.net.SocketTimeoutException();
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
                throw new java.io.InterruptedIOException();
            } catch (ExecutionException failed) {
                if (failed.getCause() instanceof IOException) throw (IOException)failed.getCause();
                throw new IOException(failed.getCause());
            } finally {
                lookup.cancel(true);
            }
        }
        for (InetAddress ip : addresses) {
            if (!allowedAddress(ip,local)) throw new RequestException(R.string.error_catalog_destination);
        }
        return addresses;
    }

    private static boolean explicitLocalAddress(URI uri) {
        String host = HttpUrl.get(uri.toASCIIString()).host();
        if (InetAddresses.isNumericAddress(host))
            return allowedAddress(InetAddresses.parseNumericAddress(host),true);
        String name = host.endsWith(".") ? host.substring(0,host.length() - 1) : host;
        return "localhost".equals(name) || !host.contains(".")
                || name.endsWith(".local") || name.endsWith(".home.arpa");
    }

    private static boolean allowedAddress(InetAddress ip,boolean local) {
        if (!local) return publicAddress(ip);
        byte[] address = ip.getAddress();
        return ip.isLoopbackAddress() || ip.isSiteLocalAddress() || ip.isLinkLocalAddress()
                || address.length == 16 && (address[0] & 0xfe) == 0xfc;
    }

    private static boolean publicAddress(InetAddress ip) {
        byte[] address = ip.getAddress();
        int first = address[0] & 255;
        int second = address[1] & 255;
        if (address.length == 16) {
            // Global unicast only. Exclude Teredo, 6to4 and special-use 2001::/23.
            return (first & 0xe0) == 0x20 && !(first == 0x20 && second == 2)
                    && !(first == 0x20 && second == 1 && ((address[2] & 255) < 2
                    || (address[2] & 255) == 13 && (address[3] & 255) == 184))
                    && !(first == 0x3f && (second & 0xf0) == 0xf0);
        }
        int third = address[2] & 255;
        return !ip.isLoopbackAddress() && !ip.isSiteLocalAddress() && !ip.isLinkLocalAddress()
                && first != 0 && first < 224
                && !(first == 100 && second >= 64 && second <= 127)
                && !(first == 192 && (second == 0 && (third == 0 || third == 2)
                || second == 88 && third == 99))
                && !(first == 198 && (second == 18 || second == 19 || second == 51 && third == 100))
                && !(first == 203 && second == 0 && third == 113);
    }

    static ResponseStream response(Response connection, long maxBytes, long timeoutMs) throws IOException {
        if (connection.body().contentLength() > maxBytes)
            throw new RequestException(R.string.error_catalog_response_limit);
        return new ResponseStream(connection.body().byteStream(),maxBytes,timeoutMs);
    }

    static final class ResponseStream extends FilterInputStream {
        private final long limit;
        private final long deadline;
        private long bytes;

        ResponseStream(InputStream stream,long limit,long timeoutMs) {
            super(stream);
            this.limit = limit;
            deadline = android.os.SystemClock.elapsedRealtime() + timeoutMs;
        }

        private void check(int count) throws IOException {
            if (Thread.currentThread().isInterrupted()) throw new java.io.InterruptedIOException();
            if (count > limit - bytes) throw new RequestException(R.string.error_catalog_response_limit);
            if (android.os.SystemClock.elapsedRealtime() > deadline) throw new java.net.SocketTimeoutException();
        }

        @Override public int read() throws IOException {
            check(0);
            int value = in.read();
            int count = value == -1 ? 0 : 1;
            check(count);
            bytes += count;
            return value;
        }

        @Override public int read(byte[] buffer, int offset, int length) throws IOException {
            check(0);
            int count = in.read(buffer,offset,(int)Math.min(length,limit - bytes + 1));
            check(count);
            if (count > 0) bytes += count;
            return count;
        }
    }

    static Feed load(String url, URI origin, String user, String password, Request request,
                     boolean local, boolean originOnly, long maxBytes) throws Exception {
        return load(url,origin,user,password,request,local,originOnly,maxBytes,XML_TIMEOUT_MS);
    }

    static Feed load(String url, URI origin, String user, String password, Request request,
                     boolean local, boolean originOnly, long maxBytes, long timeoutMs) throws Exception {
        try (Response connection = connect(url,origin,user,password,request,local,originOnly,timeoutMs);
             ResponseStream stream = response(connection,maxBytes,timeoutMs);
             BufferedInputStream input = new BufferedInputStream(stream)) {
            URI root = address(connection.request().url().toString());
            input.mark(XML_RECOVERY_LIMIT);
            try {
                Feed feed = parse(input,root);
                feed.responseBytes = stream.bytes;
                return feed;
            } catch (XmlPullParserException malformed) {
                try {
                    input.reset();
                } catch (IOException limitExceeded) {
                    throw malformed;
                }
                ByteArrayOutputStream saved = new ByteArrayOutputStream();
                byte[] buffer = new byte[8192];
                for (int count; (count = input.read(buffer)) != -1;) {
                    if (saved.size() + count > XML_RECOVERY_LIMIT) throw malformed;
                    saved.write(buffer,0,count);
                }
                String original;
                try {
                    original = StandardCharsets.UTF_8.newDecoder()
                            .decode(java.nio.ByteBuffer.wrap(saved.toByteArray())).toString();
                } catch (java.nio.charset.CharacterCodingException invalidUtf8) {
                    throw malformed;
                }
                String retry = repairXml(original,request);
                if (retry.equals(original)) throw malformed;
                byte[] repaired = retry.getBytes(StandardCharsets.UTF_8);
                if (repaired.length > maxBytes) throw new RequestException(R.string.error_catalog_response_limit);
                Feed feed = parse(new ByteArrayInputStream(repaired),root);
                feed.responseBytes = stream.bytes;
                return feed;
            }
        }
    }

    static String repairXml(String xml,Request request) throws IOException {
        StringBuilder result = new StringBuilder(xml.length());
        boolean tag = false;
        char quote = 0;
        for (int i = 0; i < xml.length(); i++) {
            if (Thread.currentThread().isInterrupted() || (request != null && request.cancelled))
                throw new java.io.InterruptedIOException();
            char c = xml.charAt(i);
            if (!tag && c == '<') {
                String endMarker = xml.startsWith("<!--",i) ? "-->"
                        : xml.startsWith("<![CDATA[",i) ? "]]>"
                        : xml.startsWith("<?",i) ? "?>" : null;
                if (endMarker != null) {
                    int end = xml.indexOf(endMarker,i+2);
                    if (end < 0) throw new RequestException(R.string.error_xml);
                    result.append(xml,i,end+endMarker.length());
                    i = end+endMarker.length()-1;
                    continue;
                }
                tag = i+1 < xml.length() && nameStart(xml.charAt(i+1));
            } else if (tag && quote == 0) {
                if (c == '>') tag = false;
                else if (c == 39 || c == 34) quote = c;
            } else if (tag && c == quote) {
                if (!attributeEnds(xml,i+1)) {
                    result.append(c == 34 ? "&quot;" : "&apos;");
                    continue;
                }
                quote = 0;
            }
            if (c == '&' && !entityAt(xml,i+1)) result.append("&amp;");
            else result.append(c);
            if (result.length() > 2 * XML_RECOVERY_LIMIT)
                throw new RequestException(R.string.error_catalog_response_limit);
        }
        if (result.length() > 2 * XML_RECOVERY_LIMIT)
            throw new RequestException(R.string.error_catalog_response_limit);
        return result.toString();
    }

    private static boolean attributeEnds(String xml,int next) {
        int i = next;
        while (i < xml.length() && Character.isWhitespace(xml.charAt(i))) i++;
        if (i == xml.length()) return true;
        if (xml.charAt(i) == '>' || xml.startsWith("/>",i)) return true;
        if (i == next || !nameStart(xml.charAt(i))) return false;
        for (i++; i < xml.length(); i++) {
            char c = xml.charAt(i);
            if (!(nameStart(c) || Character.isDigit(c) || c == '.' || c == '-')) break;
        }
        while (i < xml.length() && Character.isWhitespace(xml.charAt(i))) i++;
        return i < xml.length() && xml.charAt(i) == '=';
    }

    private static boolean nameStart(char c) {
        return Character.isLetter(c) || c == '_' || c == ':';
    }

    private static boolean entityAt(String xml,int start) {
        if (xml.startsWith("amp;",start) || xml.startsWith("lt;",start) || xml.startsWith("gt;",start)
                || xml.startsWith("quot;",start) || xml.startsWith("apos;",start)) return true;
        if (!xml.startsWith("#",start)) return false;
        boolean hex = xml.startsWith("#x",start);
        int digits = start + (hex ? 2 : 1);
        for (int i = digits; i < xml.length() && i <= digits+10; i++) {
            char c = xml.charAt(i);
            if (c == ';') return i > digits;
            if (!(c >= '0' && c <= '9' || hex && (c >= 'a' && c <= 'f' || c >= 'A' && c <= 'F'))) return false;
        }
        return false;
    }

    static Feed parse(InputStream input, URI root) throws Exception {
        XmlPullParser xml = Xml.newPullParser();
        xml.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true);
        xml.setInput(input, null);
        if (xml.nextTag() != XmlPullParser.START_TAG || !"feed".equals(xml.getName())) {
            throw new RequestException(R.string.error_feed);
        }
        Feed feed = new Feed();
        URI base = base(xml, root);
        for (int event = xml.next(); event != XmlPullParser.END_DOCUMENT; event = xml.next()) {
            if (event == XmlPullParser.END_TAG && xml.getDepth() == 1) break;
            if (event != XmlPullParser.START_TAG || xml.getDepth() != 2) continue;
            switch (xml.getName()) {
                case "title": feed.title = content(xml); break;
                case "icon":
                    URI iconBase = base(xml,base);
                    String icon = content(xml).trim();
                    if (!icon.isEmpty()) {
                        try { feed.icon = address(resolve(iconBase,icon).toString()).toString(); }
                        catch (IllegalArgumentException ignored) {}
                    }
                    break;
                case "link": addLink(feed.links, xml, base); break;
                case "entry":
                    if (feed.entries.size() >= 10_000) throw new RequestException(R.string.error_catalog_response_limit);
                    feed.entries.add(entry(xml, base(xml, base)));
                    break;
                default: break;
            }
        }
        return feed;
    }

    private static Entry entry(XmlPullParser xml, URI base) throws Exception {
        Entry entry = new Entry();
        int depth = xml.getDepth();
        for (int event = xml.next(); event != XmlPullParser.END_DOCUMENT; event = xml.next()) {
            if (event == XmlPullParser.END_TAG && xml.getDepth() == depth) return entry;
            if (event != XmlPullParser.START_TAG || xml.getDepth() != depth + 1) continue;
            switch (xml.getName()) {
                case "id": entry.id = content(xml).trim(); break;
                case "title": entry.title = content(xml); break;
                case "category":
                    String category = attribute(xml, "label");
                    if (category.isEmpty()) category = attribute(xml, "term");
                    if (!category.isEmpty()) entry.categories.add(category);
                    break;
                case "series": entry.series = content(xml); break;
                case "series_index": entry.seriesNumber = content(xml); break;
                case "summary":
                    entry.summaryIsText = "text".equalsIgnoreCase(attribute(xml,"type"));
                    entry.summary = content(xml);
                    break;
                case "content":
                case "description":
                    entry.descriptionIsText = "text".equalsIgnoreCase(attribute(xml,"type"));
                    entry.description = content(xml);
                    break;
                case "author":
                    int authorDepth = xml.getDepth();
                    while (xml.next() != XmlPullParser.END_DOCUMENT) {
                        if (xml.getEventType() == XmlPullParser.END_TAG && xml.getDepth() == authorDepth) break;
                        if (xml.getEventType() == XmlPullParser.START_TAG && "name".equals(xml.getName())) {
                            entry.authors.add(content(xml));
                        }
                    }
                    break;
                case "link": addLink(entry.links, xml, base); break;
                default: break;
            }
        }
        return entry;
    }

    private static URI base(XmlPullParser xml, URI base) {
        String value = xml.getAttributeValue("http://www.w3.org/XML/1998/namespace", "base");
        return value == null || value.isEmpty() ? base : resolve(base,value);
    }

    static URI resolve(URI base, String reference) {
        if (!reference.startsWith("?")) return base.resolve(reference);
        // URI.resolve drops the final path segment for a query-only reference.
        String basePath = base.toString().split("[?#]",2)[0];
        return URI.create(basePath + reference);
    }

    private static void addLink(List<Link> links, XmlPullParser xml, URI base) {
        String href = attribute(xml, "href");
        if (href.isEmpty()) return;
        try {
            String url = resolve(base(xml, base),href.replace("{searchTerms?}", "{searchTerms}").replace("{", "%7B").replace("}", "%7D")).toString();
            links.add(new Link(address(url).toString(), attribute(xml, "type"),
                    attribute(xml, "rel"), attribute(xml, "title")));
        } catch (IllegalArgumentException ignored) {
            // Unsupported links are skipped without discarding the catalog.
        }
    }

    private static String attribute(XmlPullParser xml, String name) {
        String value = xml.getAttributeValue(null, name);
        return value == null ? "" : value;
    }

    private static String content(XmlPullParser xml) throws Exception {
        int depth = xml.getDepth();
        StringBuilder text = new StringBuilder();
        for (int event = xml.next(); event != XmlPullParser.END_DOCUMENT; event = xml.next()) {
            if (event == XmlPullParser.END_TAG && xml.getDepth() == depth) break;
            if (event == XmlPullParser.TEXT) text.append(xml.getText());
        }
        return text.toString().trim();
    }
}
