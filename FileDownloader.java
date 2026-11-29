import java.io.*;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Scanner;
import java.util.concurrent.atomic.AtomicLong;

public class FileDownloader {
    // ===== 可配置参数 =====
    private static final int FILE_NAME_DISPLAY_LENGTH = 25;
    private static final int PROGRESS_BAR_WIDTH = 40;
    private static final double SPEED_UNIT_THRESHOLD = 1024;
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(30);
    private static final String USER_AGENT = "FileDownloader/5.0";
    private static final int MAX_REDIRECTS = 20;
    private static final int MAX_RETRIES = 3;
    private static final long RETRY_DELAY_MS = 2000;

    private static HttpClient httpClient;

    public static void main(String[] args) {
        try {
            initHttpClient();

            String url = parseUrl(args);
            if (url == null) {
                url = promptForUrl();
            }
            downloadFile(url);
        } catch (Exception e) {
            System.err.println("\nDOWNLOAD FAILED:");
            System.err.println(getFriendlyErrorMessage(e));
            System.exit(1);
        }
    }

    private static void initHttpClient() {
        HttpClient.Builder builder = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NORMAL)
                .connectTimeout(CONNECT_TIMEOUT)
                .version(HttpClient.Version.HTTP_2);

        String[] proxyVars = {"HTTPS_PROXY", "https_proxy", "HTTP_PROXY", "http_proxy", "ALL_PROXY", "all_proxy"};
        String proxyValue = null;
        for (String var : proxyVars) {
            String v = System.getenv(var);
            if (v != null && !v.isEmpty()) {
                proxyValue = v;
                System.out.println("Detected proxy from " + var + ": " + v);
                break;
            }
        }

        if (proxyValue == null) {
            String sysHost = System.getProperty("https.proxyHost");
            String sysPort = System.getProperty("https.proxyPort", "8080");
            if (sysHost != null && !sysHost.isEmpty()) {
                proxyValue = sysHost + ":" + sysPort;
                System.out.println("Using system proxy property: " + proxyValue);
            }
        }

        if (proxyValue != null) {
            try {
                URI proxyUri = proxyValue.contains("://")
                        ? new URI(proxyValue)
                        : new URI("http://" + proxyValue);
                int port = proxyUri.getPort() > 0 ? proxyUri.getPort() : 8080;
                builder.proxy(ProxySelector.of(new InetSocketAddress(proxyUri.getHost(), port)));
                System.out.println("Proxy enabled: " + proxyUri.getHost() + ":" + port);
            } catch (Exception e) {
                System.err.println("Warning: failed to parse proxy '" + proxyValue + "', ignoring. " + e.getMessage());
            }
        }

        httpClient = builder.build();
    }

    private static String parseUrl(String[] args) {
        for (String arg : args) {
            if (arg.startsWith("--URL=")) {
                return arg.substring(6).trim();
            }
        }
        return null;
    }

    private static String promptForUrl() {
        Scanner scanner = new Scanner(System.in);
        System.out.print("URL= ");
        return scanner.nextLine().trim();
    }

    private static URI validateAndParseUrl(String urlString) throws IOException {
        String cleaned = urlString
                .replace("\uFEFF", "")
                .replace("\u200B", "")
                .replace("\u00A0", " ")
                .trim();

        if (cleaned.isEmpty()) {
            throw new IOException("URL is empty");
        }

        if (!cleaned.matches("^[a-zA-Z][a-zA-Z0-9+.-]*://.*")) {
            if (cleaned.startsWith("//")) {
                cleaned = "https:" + cleaned;
            } else {
                cleaned = "https://" + cleaned;
            }
            System.out.println("Auto-prefixed URL with https:// → " + cleaned);
        }

        URI uri;
        try {
            uri = new URI(cleaned);
        } catch (URISyntaxException e) {
            throw new IOException("Invalid URL syntax: " + e.getMessage()
                    + "\n  Please check for missing slashes, spaces, or illegal characters.");
        }

        String scheme = uri.getScheme();
        if (scheme == null || !(scheme.equalsIgnoreCase("http")
                || scheme.equalsIgnoreCase("https"))) {
            throw new IOException("Unsupported protocol: " + scheme
                    + " (only http/https supported)");
        }

        String host = uri.getHost();
        if (host == null || host.isEmpty()) {
            throw new IOException("URL has no valid hostname. Full URL was: " + cleaned
                    + "\n  Example of valid URL: https://example.com/path/file.zip");
        }

        int port = uri.getPort();
        if (port > 65535) {
            throw new IOException("Invalid port: " + port);
        }

        return uri;
    }

    private static void preCheckDns(URI uri) throws IOException {
        String host = uri.getHost();
        try {
            InetAddress addr = InetAddress.getByName(host);
            System.out.println("DNS resolved: " + host + " → " + addr.getHostAddress());
        } catch (UnknownHostException e) {
            throw new IOException(
                    "Cannot resolve hostname '" + host + "'\n" +
                    "Possible causes:\n" +
                    "  1. URL typo — check spelling\n" +
                    "  2. No internet connection\n" +
                    "  3. DNS server unreachable (try: nslookup " + host + ")\n" +
                    "  4. Network blocked by firewall — try setting HTTPS_PROXY env var,\n" +
                    "     e.g.  set HTTPS_PROXY=http://127.0.0.1:7890   (Windows)\n" +
                    "           export HTTPS_PROXY=http://127.0.0.1:7890 (Linux/macOS)"
            );
        }
    }

    private static void downloadFile(String urlString) throws Exception {
        System.out.println("\nInitializing download...");
        System.out.println("Raw URL: " + urlString);

        URI uri = validateAndParseUrl(urlString);
        System.out.println("Parsed URL: " + uri);
        System.out.println("  Scheme: " + uri.getScheme());
        System.out.println("  Host:   " + uri.getHost());
        System.out.println("  Port:   " + (uri.getPort() > 0 ? uri.getPort() : (uri.getScheme().equals("https") ? 443 : 80)));
        System.out.println("  Path:   " + uri.getPath());

        preCheckDns(uri);

        HttpResponse<InputStream> response = sendWithRetries(uri);
        handleResponseErrors(response);

        OptionalLong contentLength = response.headers().firstValueAsLong("Content-Length");
        long totalBytes = contentLength.orElse(-1L);
        String fileName = getFileName(response, uri);
        Path outputPath = Paths.get(fileName).toAbsolutePath();

        checkDiskSpace(outputPath, totalBytes);

        System.out.println("Target file: " + fileName);
        System.out.println("Save path: " + outputPath);
        System.out.println();

        downloadWithProgress(response, totalBytes, outputPath);
        System.out.println("\n\nDownload completed successfully!");
        System.out.println("Saved to: " + outputPath);
    }

    private static HttpResponse<InputStream> sendWithRetries(URI uri)
            throws IOException, InterruptedException {
        IOException lastException = null;

        for (int attempt = 1; attempt <= MAX_RETRIES; attempt++) {
            HttpRequest.Builder rb = HttpRequest.newBuilder()
                    .uri(uri)
                    .timeout(CONNECT_TIMEOUT)
                    .header("User-Agent", USER_AGENT)
                    .header("Accept", "*/*");

            String host = uri.getHost().toLowerCase();
            if (host.contains("amazonaws.com")
                    || host.contains("cloudfront.net")
                    || host.contains("blob.core.windows.net")
                    || host.contains("aliyuncs.com")) {
                rb.header("Connection", "keep-alive");
            }

            try {
                HttpResponse<InputStream> response = sendRequestWithRedirects(rb, 0, uri);

                if (response.statusCode() >= 500 && attempt < MAX_RETRIES) {
                    System.err.println("Server error " + response.statusCode()
                            + ", retrying (" + attempt + "/" + MAX_RETRIES + ")...");
                    response.body().close();
                    Thread.sleep(RETRY_DELAY_MS);
                    continue;
                }
                return response;
            } catch (HttpTimeoutException | ConnectException e) {
                lastException = (IOException) e;
                if (attempt < MAX_RETRIES) {
                    System.err.println("Connection failed (" + e.getMessage()
                            + "), retry " + attempt + "/" + MAX_RETRIES
                            + " in " + (RETRY_DELAY_MS / 1000) + "s...");
                    Thread.sleep(RETRY_DELAY_MS);
                }
            } catch (IOException e) {
                throw e;
            }
        }

        throw new IOException(
                "Failed after " + MAX_RETRIES + " attempts.\n"
                + "Last error: " + (lastException != null ? lastException.getMessage() : "unknown")
                + "\n  → Try increasing connect timeout or using a proxy.");
    }

    private static HttpResponse<InputStream> sendRequestWithRedirects(
            HttpRequest.Builder rb, int redirectCount, URI originalUri)
            throws IOException, InterruptedException {
        if (redirectCount > MAX_REDIRECTS) {
            throw new IOException("Too many redirects (max " + MAX_REDIRECTS + ")");
        }

        HttpResponse<InputStream> response = httpClient.send(
                rb.GET().build(),
                HttpResponse.BodyHandlers.ofInputStream()
        );

        int code = response.statusCode();
        if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
            Optional<String> loc = response.headers().firstValue("Location");
            if (loc.isPresent()) {
                String newLoc = loc.get();
                System.out.println("Redirect " + code + " → " + newLoc);
                response.body().close();
                URI newUri = originalUri.resolve(newLoc);
                HttpRequest.Builder newRb = HttpRequest.newBuilder()
                        .uri(newUri)
                        .timeout(CONNECT_TIMEOUT)
                        .header("User-Agent", USER_AGENT)
                        .header("Accept", "*/*");
                return sendRequestWithRedirects(newRb, redirectCount + 1, newUri);
            }
        }
        return response;
    }

    private static void checkDiskSpace(Path outputPath, long fileSize) throws IOException {
        if (fileSize <= 0) return;
        File dir = outputPath.getParent() != null
                ? outputPath.getParent().toFile()
                : new File(".");
        long free = dir.getFreeSpace();
        if (free < fileSize + (10L * 1024 * 1024)) {
            throw new IOException(String.format(
                    "Insufficient disk space.\n  Required: %.1fMB\n  Available: %.1fMB",
                    fileSize / 1048576.0, free / 1048576.0));
        }
    }

    // ★★★ 关键修复：参数类型从 HttpResponse<?> 改为 HttpResponse<InputStream> ★★★
    private static void handleResponseErrors(HttpResponse<InputStream> response) throws IOException {
        int status = response.statusCode();
        if (status >= 400) {
            String body;
            try (InputStream is = response.body()) {
                body = new String(is.readAllBytes(), StandardCharsets.UTF_8);
            }
            String hint = "";
            if (status == 401 || status == 403) {
                hint = "\n  → URL may be expired or requires authentication (S3 presigned URL expired?)";
            } else if (status == 404) {
                hint = "\n  → File not found. Check the URL path.";
            } else if (status == 429) {
                hint = "\n  → Too many requests. Wait a bit and try again.";
            }
            throw new IOException("HTTP " + status + " error" + hint
                    + "\n  Server response: " + body.substring(0, Math.min(500, body.length())));
        }
    }

    private static void downloadWithProgress(HttpResponse<InputStream> response,
                                             long totalBytes,
                                             Path outputPath) throws IOException {
        try (InputStream in = response.body()) {
            AtomicLong downloadedBytes = new AtomicLong(0);
            long startTime = System.currentTimeMillis();
            String displayName = formatDisplayName(outputPath.getFileName().toString());

            InputStream progressStream = new InputStream() {
                @Override
                public int read() throws IOException {
                    int data = in.read();
                    if (data != -1) {
                        downloadedBytes.incrementAndGet();
                        printProgress(totalBytes, downloadedBytes.get(), startTime, displayName);
                    }
                    return data;
                }

                @Override
                public int read(byte[] b, int off, int len) throws IOException {
                    int n = in.read(b, off, len);
                    if (n != -1) {
                        downloadedBytes.addAndGet(n);
                        printProgress(totalBytes, downloadedBytes.get(), startTime, displayName);
                    }
                    return n;
                }
            };

            Files.copy(progressStream, outputPath, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static String getFileName(HttpResponse<InputStream> response, URI uri) {
        Optional<String> disposition = response.headers().firstValue("Content-Disposition");
        if (disposition.isPresent()) {
            String value = disposition.get();
            int idx = value.toLowerCase().indexOf("filename*=");
            if (idx >= 0) {
                String sub = value.substring(idx + 10).split(";")[0].trim();
                int qidx = sub.indexOf("''");
                if (qidx > 0) sub = sub.substring(qidx + 2);
                return sanitizeFileName(decodeUrl(sub));
            }
            idx = value.toLowerCase().indexOf("filename=");
            if (idx >= 0) {
                String sub = value.substring(idx + 9).split(";")[0]
                        .replace("\"", "").trim();
                return sanitizeFileName(decodeUrl(sub));
            }
        }

        String path = uri.getPath();
        String name = path.substring(path.lastIndexOf('/') + 1);
        if (name == null || name.isEmpty()) {
            String query = uri.getQuery();
            if (query != null) {
                for (String kv : query.split("&")) {
                    if (kv.startsWith("filename=") || kv.startsWith("file=")) {
                        name = kv.substring(kv.indexOf('=') + 1);
                        break;
                    }
                }
            }
            if (name == null || name.isEmpty()) {
                name = "download_" + System.currentTimeMillis();
            }
        }
        return sanitizeFileName(decodeUrl(name));
    }

    private static String decodeUrl(String encoded) {
        try {
            return URLDecoder.decode(encoded, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return encoded;
        }
    }

    private static String sanitizeFileName(String name) {
        name = name.replaceAll("[\\\\/:*?\"<>|\\x00-\\x1F]", "_");
        if (name.length() > 200) {
            String ext = "";
            int dot = name.lastIndexOf('.');
            if (dot > 0 && name.length() - dot < 10) {
                ext = name.substring(dot);
            }
            name = name.substring(0, 200 - ext.length()) + ext;
        }
        return name.isEmpty() ? "download_" + System.currentTimeMillis() : name;
    }

    private static String formatDisplayName(String fullName) {
        if (fullName.length() <= FILE_NAME_DISPLAY_LENGTH) {
            return String.format("%-" + FILE_NAME_DISPLAY_LENGTH + "s", fullName);
        }
        return "..." + fullName.substring(fullName.length() - FILE_NAME_DISPLAY_LENGTH + 3);
    }

    private static void printProgress(long total, long downloaded, long startTime, String fileName) {
        double elapsedSec = (System.currentTimeMillis() - startTime) / 1000.0;
        double speed = elapsedSec > 0.1 ? downloaded / elapsedSec : 0;

        StringBuilder sb = new StringBuilder("\r");
        sb.append(fileName).append(" [");

        if (total > 0) {
            double percent = downloaded * 100.0 / total;
            int filled = (int) (PROGRESS_BAR_WIDTH * percent / 100);
            sb.append("=".repeat(filled))
              .append(" ".repeat(PROGRESS_BAR_WIDTH - filled))
              .append(String.format("] %5.1f%% ", percent));
            if (speed > 0) {
                double remaining = (total - downloaded) / speed;
                sb.append(String.format("ETA %4.0fs ", remaining));
            }
        } else {
            sb.append("=".repeat(PROGRESS_BAR_WIDTH)).append("] ");
        }

        sb.append(formatSize(downloaded));
        if (total > 0) sb.append("/").append(formatSize(total));
        sb.append(" @ ").append(formatSpeed(speed));

        System.out.print(sb);
    }

    private static String formatSize(long bytes) {
        if (bytes < 1024) return bytes + "B";
        if (bytes < 1048576) return String.format("%.1fKB", bytes / 1024.0);
        if (bytes < 1073741824) return String.format("%.1fMB", bytes / 1048576.0);
        return String.format("%.2fGB", bytes / 1073741824.0);
    }

    private static String formatSpeed(double bytesPerSec) {
        double kb = bytesPerSec / 1024;
        if (kb >= SPEED_UNIT_THRESHOLD) return String.format("%.1fMB/s", kb / 1024);
        return String.format("%.1fKB/s", kb);
    }

    private static String getFriendlyErrorMessage(Throwable e) {
        StringBuilder sb = new StringBuilder();
        Throwable cur = e;
        int depth = 0;
        while (cur != null && depth < 6) {
            String name = cur.getClass().getSimpleName();
            String msg = cur.getMessage();

            if (cur instanceof java.nio.channels.UnresolvedAddressException) {
                sb.append("  ⚠ DNS resolution failed (UnresolvedAddressException)\n")
                  .append("    → Check URL spelling / network / proxy settings\n");
            } else if (cur instanceof UnknownHostException) {
                sb.append("  ⚠ Unknown host: ").append(msg).append("\n");
            } else if (cur instanceof ConnectException) {
                sb.append("  ⚠ Cannot connect to server");
                if (msg != null && !msg.isEmpty()) sb.append(": ").append(msg);
                sb.append("\n    → Server down, wrong port, or firewall blocking\n");
            } else if (cur instanceof HttpTimeoutException) {
                sb.append("  ⚠ Connection timeout (>").append(CONNECT_TIMEOUT.toSeconds()).append("s)\n");
            } else if (cur instanceof javax.net.ssl.SSLException) {
                sb.append("  ⚠ SSL/TLS handshake failed: ").append(msg).append("\n")
                  .append("    → Certificate issue or server requires specific TLS version\n");
            } else if (cur instanceof SocketException) {
                sb.append("  ⚠ Network error: ").append(msg).append("\n");
            } else if (cur instanceof IOException) {
                sb.append("  ⚠ ").append(msg != null ? msg : name).append("\n");
            } else {
                sb.append("  ⚠ ").append(name).append(": ").append(msg).append("\n");
            }
            cur = cur.getCause();
            depth++;
            if (cur == e) break;
        }
        return sb.toString();
    }
}
