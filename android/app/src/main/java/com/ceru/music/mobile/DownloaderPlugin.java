package com.ceru.music.mobile;

import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.Environment;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Streams an audio file to the app's external Music directory so downloads do
 * not have to be buffered in the WebView and can report real progress.
 * Every hop is validated against the same SSRF rules as SecureHttpPlugin.
 */
@CapacitorPlugin(name = "Downloader")
public class DownloaderPlugin extends Plugin {
    private static final int MAX_REDIRECTS = 5;
    private static final long PROGRESS_INTERVAL_MS = 250L;
    private static final String BLOCKED_MESSAGE = "出于安全原因，不能访问本机、回环或局域网地址";

    private final ExecutorService executor = Executors.newFixedThreadPool(3);
    private final Map<String, Job> jobs = new ConcurrentHashMap<>();

    private static final class Job {
        volatile boolean cancelled;
    }

    @PluginMethod
    public void download(PluginCall call) {
        String id = call.getString("id");
        String url = call.getString("url");
        String fileName = call.getString("fileName", "audio.mp3");
        JSObject headers = call.getObject("headers", new JSObject());
        if (id == null || id.isEmpty()) {
            call.reject("下载任务缺少标识");
            return;
        }
        if (url == null || url.isEmpty()) {
            call.reject("下载地址为空");
            return;
        }
        Job job = new Job();
        jobs.put(id, job);
        final String safeName = sanitizeFileName(fileName);
        executor.execute(() -> {
            try {
                MusicFoldersPlugin.Target target = MusicFoldersPlugin.create(getContext(), safeName);
                try {
                    long size = perform(id, url, headers, target, job);
                    if (job.cancelled) throw new Exception("已取消");
                    JSObject result = target.finish(size); result.put("id", id); call.resolve(result);
                } catch (Exception error) { target.abort(); throw error; }
            } catch (Exception error) {
                call.reject(messageOf(error));
            } finally {
                jobs.remove(id);
            }
        });
    }

    /** Update APKs must never go through MediaStore audio; write to app-private Downloads. */
    @PluginMethod
    public void downloadUpdate(PluginCall call) {
        String id = call.getString("id");
        String url = call.getString("url");
        String fileName = call.getString("fileName", "CeruMusic-update.apk");
        JSObject headers = call.getObject("headers", new JSObject());
        if (id == null || id.isEmpty() || url == null || url.isEmpty()) {
            call.reject("更新下载缺少标识或地址");
            return;
        }
        Job job = new Job();
        jobs.put(id, job);
        final String safeName = sanitizeFileName(fileName);
        executor.execute(() -> {
            File target = new File(updateDir(), safeName);
            try {
                if (target.exists() && !target.delete()) throw new Exception("无法替换旧更新包");
                if (target.getParentFile() != null && !target.getParentFile().exists() && !target.getParentFile().mkdirs()) {
                    throw new Exception("无法创建更新目录");
                }
                long size = performToFile(id, url, headers, target, job);
                if (job.cancelled) throw new Exception("已取消");
                JSObject result = new JSObject();
                result.put("id", id);
                result.put("path", target.getAbsolutePath());
                result.put("fileName", target.getName());
                result.put("size", size);
                call.resolve(result);
            } catch (Exception error) {
                if (target.exists()) target.delete();
                call.reject(messageOf(error));
            } finally {
                jobs.remove(id);
            }
        });
    }

    @PluginMethod public void deleteUpdate(PluginCall call) {
        String path = call.getString("path", "");
        try {
            File file = new File(path);
            if (file.exists() && !file.delete()) throw new Exception("删除更新包失败");
            call.resolve();
        } catch (Exception error) { call.reject(messageOf(error)); }
    }

    @PluginMethod
    public void cancel(PluginCall call) {
        String id = call.getString("id");
        Job job = id == null ? null : jobs.get(id);
        if (job != null) job.cancelled = true;
        call.resolve();
    }

    @PluginMethod public void stat(PluginCall call) {
        String path = call.getString("path", "");
        try {
            long size;
            if (path.startsWith("content://")) {
                Uri uri = Uri.parse(path);
                if (!MusicFoldersPlugin.managedUri(getContext(),uri)) throw new Exception("不是本应用创建的下载文件");
                try (android.content.res.AssetFileDescriptor fd = getContext().getContentResolver().openAssetFileDescriptor(uri,"r")) {
                    if (fd == null) throw new Exception("下载文件无法打开"); size = fd.getLength();
                }
            } else { File file = MusicFoldersPlugin.legacyFile(getContext(),path); if (!file.isFile()) throw new Exception("下载文件不存在"); size = file.length(); }
            JSObject result = new JSObject(); result.put("size",size); call.resolve(result);
        } catch (Exception error) { call.reject(messageOf(error)); }
    }
    @PluginMethod public void delete(PluginCall call) {
        String path=call.getString("path", ""), name=call.getString("fileName", "");
        try {
            if (path.startsWith("content://")) {
                Uri uri=Uri.parse(path);if(!MusicFoldersPlugin.managedUri(getContext(),uri))throw new Exception("不能删除未由本应用创建的文件");
                if (MusicFoldersPlugin.deleteFile(getContext(),uri)) MusicFoldersPlugin.forget(getContext(),uri);
                else throw new Exception("删除文件失败，请检查文件夹授权");
            } else {
                File file=path.isEmpty()?new File(musicDir(),name):MusicFoldersPlugin.legacyFile(getContext(),path);
                file=MusicFoldersPlugin.legacyFile(getContext(),file.getAbsolutePath());
                if(file.exists()&&!file.delete())throw new Exception("删除文件失败");
            }
            call.resolve();
        }catch(Exception error){call.reject(messageOf(error));}
    }
    @PluginMethod public void exportLegacy(PluginCall call) {
        String path=call.getString("path", ""), name=sanitizeFileName(call.getString("fileName","audio.mp3"));
        executor.execute(()->{
            MusicFoldersPlugin.Target target=null;
            try {
                File original=MusicFoldersPlugin.legacyFile(getContext(),path);if(!original.isFile()||original.length()==0)throw new Exception("旧版下载文件不存在");
                target=MusicFoldersPlugin.create(getContext(),name);long copied=0;
                try(InputStream input=new FileInputStream(original);OutputStream output=target.open()){
                    byte[] buffer=new byte[16*1024];int read;while((read=input.read(buffer))!=-1){output.write(buffer,0,read);copied+=read;}
                }
                if(copied!=original.length())throw new Exception("导出文件不完整，旧文件仍保留");
                call.resolve(target.finish(copied));
            }catch(Exception error){if(target!=null)target.abort();call.reject(messageOf(error));}
        });
    }

    // ------------------------------------------------------------ tag writing

    /**
     * Rewrites a finished download so its cover and lyrics live inside the audio
     * file itself. Players that ignore sidecar files still show them this way.
     *
     * <p>Only files this app created are touched: {@code path} is the value the
     * download resolved with, and content:// entries must be registered in
     * {@link MusicFoldersPlugin}. Failures are reported but never break the
     * download itself — the song is already safely in the folder.</p>
     */
    @PluginMethod
    public void embedTags(final PluginCall call) {
        final String path = call.getString("path", "");
        final String fileName = call.getString("fileName", "");
        final String coverUrl = call.getString("coverUrl", "");
        final String title = call.getString("title", "");
        final String artist = call.getString("artist", "");
        final String album = call.getString("album", "");
        final String lyrics = call.getString("lyrics", "");
        if (path.isEmpty()) {
            call.reject("缺少下载文件路径");
            return;
        }
        executor.execute(() -> {
            try {
                boolean tagged = embedInto(path, fileName, coverUrl, title, artist, album, lyrics);
                JSObject result = new JSObject();
                result.put("tagged", tagged);
                call.resolve(result);
            } catch (Exception error) {
                call.reject(messageOf(error));
            }
        });
    }

    /** Writes a text sidecar (the .lrc) next to a finished download. */
    @PluginMethod
    public void writeSidecar(final PluginCall call) {
        final String path = call.getString("path", "");
        final String name = call.getString("fileName", "");
        final String text = call.getString("text", "");
        if (path.isEmpty() || name.isEmpty()) {
            call.reject("缺少下载文件路径或文件名");
            return;
        }
        executor.execute(() -> {
            try {
                byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
                Uri target;
                if (path.startsWith("content://")) {
                    Uri audio = Uri.parse(path);
                    requireManaged(audio);
                    target = MusicFoldersPlugin.createSidecar(getContext(), name);
                } else {
                    File audio = MusicFoldersPlugin.legacyFile(getContext(), path);
                    File sibling = new File(audio.getParentFile(), name);
                    try (OutputStream output = new FileOutputStream(sibling, false)) {
                        output.write(bytes);
                    }
                    JSObject result = new JSObject();
                    result.put("fileName", name);
                    result.put("path", sibling.getAbsolutePath());
                    result.put("size", bytes.length);
                    call.resolve(result);
                    return;
                }
                try (OutputStream output = getContext().getContentResolver().openOutputStream(target, "w")) {
                    if (output == null) throw new Exception("无法写入歌词文件");
                    output.write(bytes);
                }
                JSObject result = new JSObject();
                result.put("fileName", name);
                result.put("path", target.toString());
                result.put("size", bytes.length);
                call.resolve(result);
            } catch (Exception error) {
                call.reject(messageOf(error));
            }
        });
    }

    /** Removes the .lrc companion written by {@link #writeSidecar}. */
    @PluginMethod
    public void deleteSidecar(PluginCall call) {
        String path = call.getString("path", "");
        String fileName = call.getString("fileName", "");
        try {
            boolean removed = false;
            if (!fileName.isEmpty()) {
                if (path.startsWith("content://")) {
                    Uri audio = Uri.parse(path);
                    requireManaged(audio);
                    removed = MusicFoldersPlugin.deleteSidecar(getContext(), audio, fileName);
                } else {
                    File audio = MusicFoldersPlugin.legacyFile(getContext(), path);
                    File sibling = new File(audio.getParentFile(), fileName);
                    removed = sibling.exists() && sibling.delete();
                }
            }
            JSObject result = new JSObject();
            result.put("deleted", removed);
            call.resolve(result);
        } catch (Exception error) {
            call.reject(messageOf(error));
        }
    }

    private boolean embedInto(String path, String fileName, String coverUrl, String title,
                              String artist, String album, String lyrics) throws Exception {
        String extension = extensionOf(fileName.isEmpty() ? nameOf(path) : fileName);
        if (!AudioTagger.supports(extension)) return false;
        byte[] cover = coverUrl.isEmpty() ? null : downloadCover(coverUrl);
        File input = File.createTempFile("ceru-tag-in-", ".tmp", getContext().getCacheDir());
        File output = File.createTempFile("ceru-tag-out-", ".tmp", getContext().getCacheDir());
        try {
            try (InputStream source = openAudio(path);
                 OutputStream into = new FileOutputStream(input)) {
                copyStream(source, into);
            }
            AudioTagger.embed(input, output, extension,
                    new AudioTagger.Meta(title, artist, album, lyrics, cover));
            writeAudioBack(path, output);
            return true;
        } finally {
            //noinspection ResultOfMethodCallIgnored
            input.delete();
            //noinspection ResultOfMethodCallIgnored
            output.delete();
        }
    }

    private InputStream openAudio(String path) throws Exception {
        if (path.startsWith("content://")) {
            Uri uri = Uri.parse(path);
            requireManaged(uri);
            InputStream stream = getContext().getContentResolver().openInputStream(uri);
            if (stream == null) throw new Exception("下载文件无法打开");
            return stream;
        }
        return new FileInputStream(MusicFoldersPlugin.legacyFile(getContext(), path));
    }

    private void writeAudioBack(String path, File source) throws Exception {
        if (path.startsWith("content://")) {
            Uri uri = Uri.parse(path);
            requireManaged(uri);
            try (InputStream input = new FileInputStream(source);
                 OutputStream output = getContext().getContentResolver().openOutputStream(uri, "wt")) {
                if (output == null) throw new Exception("无法写入下载文件");
                copyStream(input, output);
            }
            return;
        }
        File target = MusicFoldersPlugin.legacyFile(getContext(), path);
        try (InputStream input = new FileInputStream(source);
             OutputStream output = new FileOutputStream(target, false)) {
            copyStream(input, output);
        }
    }

    private void requireManaged(Uri uri) throws Exception {
        if (!MusicFoldersPlugin.managedUri(getContext(), uri)) {
            throw new Exception("不是本应用创建的下载文件");
        }
    }

    /** Fetches the cover bytes; any failure simply leaves the cover out. */
    private byte[] downloadCover(String url) {
        try {
            String currentUrl = url;
            for (int redirects = 0; redirects <= MAX_REDIRECTS; redirects++) {
                URL target = new URL(currentUrl);
                validateUrl(target);
                HttpURLConnection connection = (HttpURLConnection) target.openConnection();
                connection.setInstanceFollowRedirects(false);
                connection.setConnectTimeout(15_000);
                connection.setReadTimeout(20_000);
                connection.setRequestMethod("GET");
                int status = connection.getResponseCode();
                if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
                    String location = connection.getHeaderField("Location");
                    connection.disconnect();
                    if (location == null || location.isEmpty()) return null;
                    currentUrl = new URL(target, location).toString();
                    continue;
                }
                if (status < 200 || status >= 300) {
                    connection.disconnect();
                    return null;
                }
                try (InputStream input = connection.getInputStream()) {
                    return readAll(input, 8L * 1024 * 1024);
                } finally {
                    connection.disconnect();
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private static String nameOf(String path) {
        if (path.startsWith("content://")) return "";
        int slash = path.lastIndexOf('/');
        return slash >= 0 ? path.substring(slash + 1) : path;
    }

    private static String extensionOf(String name) {
        int dot = name.lastIndexOf('.');
        return dot >= 0 ? name.substring(dot + 1).toLowerCase(Locale.ROOT) : "";
    }

    private static byte[] readAll(InputStream input, long limit) throws Exception {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        byte[] chunk = new byte[16 * 1024];
        long total = 0;
        int read;
        while ((read = input.read(chunk)) != -1) {
            total += read;
            if (total > limit) throw new Exception("文件过大");
            buffer.write(chunk, 0, read);
        }
        return buffer.toByteArray();
    }

    private static void copyStream(InputStream input, OutputStream output) throws Exception {
        byte[] buffer = new byte[64 * 1024];
        int read;
        while ((read = input.read(buffer)) != -1) {
            output.write(buffer, 0, read);
        }
    }

    private File updateDir() {
        File base = getContext().getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
        File dir = base == null ? new File(getContext().getFilesDir(), "updates") : new File(base, "updates");
        if (!dir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
        }
        return dir;
    }

    private long performToFile(String id, String initialUrl, JSObject initialHeaders, File target, Job job) throws Exception {
        String currentUrl = initialUrl;
        JSObject headers = initialHeaders;
        for (int redirects = 0; redirects <= MAX_REDIRECTS; redirects++) {
            if (job.cancelled) throw new Exception("已取消");
            URL url = new URL(currentUrl);
            validateUrl(url);
            HttpURLConnection connection = (HttpURLConnection) url.openConnection();
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(30_000);
            connection.setReadTimeout(60_000);
            connection.setRequestMethod("GET");
            applyHeaders(connection, headers);
            int status = connection.getResponseCode();
            if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
                String location = connection.getHeaderField("Location");
                connection.disconnect();
                if (location == null || location.isEmpty()) throw new Exception("重定向缺少目标地址");
                if (redirects == MAX_REDIRECTS) throw new Exception("重定向次数过多");
                URL next = new URL(url, location);
                if (!sameOrigin(url, next)) headers = stripSensitiveHeaders(headers);
                currentUrl = next.toString();
                continue;
            }
            if (status < 200 || status >= 300) {
                connection.disconnect();
                throw new Exception("下载失败: HTTP " + status);
            }
            long total = contentLength(connection);
            long received = 0;
            long lastSent = 0L;
            byte[] buffer = new byte[16 * 1024];
            try (InputStream input = connection.getInputStream();
                 OutputStream output = new FileOutputStream(target)) {
                int read;
                while ((read = input.read(buffer)) != -1) {
                    if (job.cancelled) throw new Exception("已取消");
                    output.write(buffer, 0, read);
                    received += read;
                    long now = System.currentTimeMillis();
                    if (now - lastSent >= PROGRESS_INTERVAL_MS) {
                        lastSent = now;
                        emitProgress(id, received, total);
                    }
                }
            } finally {
                connection.disconnect();
            }
            emitProgress(id, received, total);
            if (received == 0) throw new Exception("下载内容为空");
            if (total > 0 && received != total) throw new Exception("下载文件不完整");
            return received;
        }
        throw new Exception("重定向次数过多");
    }

    private long perform(String id, String initialUrl, JSObject initialHeaders, MusicFoldersPlugin.Target target, Job job)
            throws Exception {
        String currentUrl = initialUrl;
        JSObject headers = initialHeaders;
        for (int redirects = 0; redirects <= MAX_REDIRECTS; redirects++) {
            if (job.cancelled) throw new Exception("已取消");
            URL url = new URL(currentUrl);
            validateUrl(url);

            HttpURLConnection connection = (HttpURLConnection) url.openConnection();
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(30_000);
            connection.setReadTimeout(60_000);
            connection.setRequestMethod("GET");
            applyHeaders(connection, headers);

            int status = connection.getResponseCode();
            if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
                String location = connection.getHeaderField("Location");
                connection.disconnect();
                if (location == null || location.isEmpty()) {
                    throw new Exception("重定向缺少目标地址");
                }
                if (redirects == MAX_REDIRECTS) throw new Exception("重定向次数过多");
                URL next = new URL(url, location);
                if (!sameOrigin(url, next)) headers = stripSensitiveHeaders(headers);
                currentUrl = next.toString();
                continue;
            }
            if (status < 200 || status >= 300) {
                connection.disconnect();
                throw new Exception("下载失败: HTTP " + status);
            }

            long total = contentLength(connection);
            long received = 0;
            long lastSent = 0L;
            byte[] buffer = new byte[16 * 1024];
            try (InputStream input = connection.getInputStream();
                 OutputStream output = target.open()) {
                int read;
                while ((read = input.read(buffer)) != -1) {
                    if (job.cancelled) throw new Exception("已取消");
                    output.write(buffer, 0, read);
                    received += read;
                    long now = System.currentTimeMillis();
                    if (now - lastSent >= PROGRESS_INTERVAL_MS) {
                        lastSent = now;
                        emitProgress(id, received, total);
                    }
                }
            } finally {
                connection.disconnect();
            }
            emitProgress(id, received, total);
            if (received == 0) throw new Exception("下载内容为空");
            if (total > 0 && received != total) throw new Exception("下载文件不完整");
            return received;
        }
        throw new Exception("重定向次数过多");
    }

    private static long contentLength(HttpURLConnection connection) {
        // URLConnection.getContentLengthLong is API 24; headers also support >2 GB on API 23.
        try { long value=Long.parseLong(connection.getHeaderField("Content-Length"));return value>=0?value:-1; }
        catch (RuntimeException ignored) { return -1; }
    }

    private void emitProgress(String id, long received, long total) {
        JSObject event = new JSObject();
        event.put("id", id);
        event.put("received", received);
        event.put("total", total);
        notifyListeners("progress", event);
    }

    private File musicDir() {
        File dir = getContext().getExternalFilesDir(Environment.DIRECTORY_MUSIC);
        if (dir == null) dir = new File(getContext().getFilesDir(), "Music");
        if (!dir.exists() && !dir.mkdirs()) {
            dir = new File(getContext().getFilesDir(), "Music");
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
        }
        return dir;
    }

    private File uniqueFile(String fileName) {
        File dir = musicDir();
        File candidate = new File(dir, fileName);
        if (!candidate.exists()) return candidate;
        int dot = fileName.lastIndexOf('.');
        String base = dot > 0 ? fileName.substring(0, dot) : fileName;
        String ext = dot > 0 ? fileName.substring(dot) : "";
        for (int index = 1; index < 1000; index++) {
            candidate = new File(dir, base + " (" + index + ")" + ext);
            if (!candidate.exists()) return candidate;
        }
        return new File(dir, System.currentTimeMillis() + ext);
    }

    private static String sanitizeFileName(String value) {
        String name = value == null ? "" : value.trim();
        name = name.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_");
        name = name.replaceAll("^[.\\s]+", "").replaceAll("[.\\s]+$", "");
        if (name.isEmpty()) name = "audio";
        if (name.length() > 120) {
            int dot = name.lastIndexOf('.');
            String ext = dot > 0 && name.length() - dot <= 6 ? name.substring(dot) : "";
            name = name.substring(0, 120 - ext.length()) + ext;
        }
        if (!name.contains(".")) name = name + ".mp3";
        return name;
    }

    private static String messageOf(Exception error) {
        return error.getMessage() == null ? "下载失败" : error.getMessage();
    }

    private void validateUrl(URL url) throws Exception {
        String scheme = url.getProtocol();
        if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
            throw new Exception("只支持 HTTP/HTTPS 下载");
        }
        URI uri = url.toURI();
        if (uri.getUserInfo() != null) throw new Exception("下载地址不能包含用户名或密码");
        String host = url.getHost();
        if (host == null || host.isEmpty()) throw new Exception("无效的下载地址");
        InetAddress[] addresses = InetAddress.getAllByName(host);
        if (addresses.length == 0) throw new Exception("无法解析服务器地址");
        boolean vpnActive = isVpnActive();
        boolean domainName = !isIpLiteral(host);
        for (InetAddress address : addresses) {
            if (isBlockedAddress(address)) {
                if (isVpnFakeAddress(address) && (vpnActive || domainName)) continue;
                throw new Exception(BLOCKED_MESSAGE);
            }
        }
    }

    private static boolean isIpLiteral(String host) {
        return host.indexOf(':') >= 0 || host.matches("\\d{1,3}(\\.\\d{1,3}){3}");
    }

    private boolean isVpnActive() {
        ConnectivityManager manager =
                (ConnectivityManager) getContext().getSystemService(Context.CONNECTIVITY_SERVICE);
        if (manager == null) return false;
        Network network = manager.getActiveNetwork();
        if (network == null) return false;
        NetworkCapabilities capabilities = manager.getNetworkCapabilities(network);
        return capabilities != null && capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN);
    }

    private static boolean isVpnFakeAddress(InetAddress address) {
        byte[] bytes = address.getAddress();
        if (bytes.length == 4) {
            int a = bytes[0] & 0xff;
            int b = bytes[1] & 0xff;
            return (a == 198 && (b == 18 || b == 19)) || (a == 100 && b >= 64 && b <= 127);
        }
        if (bytes.length == 16) return (bytes[0] & 0xfe) == 0xfc;
        return false;
    }

    private static boolean isBlockedAddress(InetAddress address) {
        if (address.isAnyLocalAddress() || address.isLoopbackAddress()
                || address.isLinkLocalAddress() || address.isSiteLocalAddress()
                || address.isMulticastAddress()) {
            return true;
        }
        byte[] bytes = address.getAddress();
        if (bytes.length == 4) {
            int a = bytes[0] & 0xff;
            int b = bytes[1] & 0xff;
            if (a == 0 || a == 10 || a == 127 || a >= 224) return true;
            if (a == 169 && b == 254) return true;
            if (a == 172 && b >= 16 && b <= 31) return true;
            if (a == 192 && b == 168) return true;
            if (a == 100 && b >= 64 && b <= 127) return true;
            if (a == 192 && b == 0) return true;
            if (a == 198 && (b == 18 || b == 19)) return true;
            if (a == 198 && b == 51) return true;
            if (a == 203 && b == 0) return true;
        } else if (bytes.length == 16) {
            int first = bytes[0] & 0xff;
            if ((first & 0xfe) == 0xfc) return true;
            if (first == 0xfe && (bytes[1] & 0xc0) == 0x80) return true;
            boolean mapped = true;
            for (int i = 0; i < 10; i++) {
                if (bytes[i] != 0) {
                    mapped = false;
                    break;
                }
            }
            if (mapped && bytes[10] == (byte) 0xff && bytes[11] == (byte) 0xff) {
                int a = bytes[12] & 0xff;
                int b = bytes[13] & 0xff;
                return a == 0 || a == 10 || a == 127 || a >= 224
                        || (a == 169 && b == 254)
                        || (a == 172 && b >= 16 && b <= 31)
                        || (a == 192 && b == 168)
                        || (a == 100 && b >= 64 && b <= 127);
            }
        }
        return false;
    }

    private static boolean sameOrigin(URL first, URL second) {
        return first.getProtocol().equalsIgnoreCase(second.getProtocol())
                && first.getHost().equalsIgnoreCase(second.getHost())
                && effectivePort(first) == effectivePort(second);
    }

    private static int effectivePort(URL url) {
        if (url.getPort() >= 0) return url.getPort();
        return "https".equalsIgnoreCase(url.getProtocol()) ? 443 : 80;
    }

    private static JSObject stripSensitiveHeaders(JSObject headers) throws Exception {
        JSObject filtered = new JSObject();
        Iterator<String> keys = headers.keys();
        while (keys.hasNext()) {
            String name = keys.next();
            String lower = name.toLowerCase(Locale.ROOT);
            if (lower.contains("authorization") || lower.contains("cookie")
                    || lower.contains("token") || lower.contains("key")) continue;
            filtered.put(name, headers.getString(name));
        }
        return filtered;
    }

    private static void applyHeaders(HttpURLConnection connection, JSObject headers) {
        Iterator<String> keys = headers.keys();
        while (keys.hasNext()) {
            String name = keys.next();
            String lower = name.toLowerCase(Locale.ROOT);
            if (lower.equals("host") || lower.equals("connection") || lower.equals("content-length")
                    || lower.equals("transfer-encoding") || lower.startsWith("proxy-")
                    || lower.equals("upgrade") || lower.equals("accept-encoding")
                    || lower.equals("range")) continue;
            String value = headers.getString(name);
            if (value == null || value.contains("\r") || value.contains("\n")) continue;
            connection.setRequestProperty(name, value);
        }
    }

    @Override
    protected void handleOnDestroy() {
        for (Job job : jobs.values()) job.cancelled = true;
        executor.shutdownNow();
        super.handleOnDestroy();
    }
}
