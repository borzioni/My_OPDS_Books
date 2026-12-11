package dev.catalogshelf;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

final class GitHubUpdates {
    private static final Pattern REPOSITORY = Pattern.compile("[A-Za-z0-9-]+/[A-Za-z0-9_.-]+");
    private static final Pattern TAG = Pattern.compile("v?([0-9]+[.][0-9]+[.][0-9]+-([0-9]+))");
    private static final long MAX_RESPONSE_BYTES = 1024 * 1024;
    private static final long MAX_APK_BYTES = 256L * 1024 * 1024;
    private static final OkHttpClient CLIENT = new OkHttpClient.Builder()
            .callTimeout(15, TimeUnit.SECONDS).followSslRedirects(false).build();

    final String version;
    private final long versionCode;
    private final String downloadUrl;

    private GitHubUpdates(String version, long versionCode, String downloadUrl) {
        this.version = version;
        this.versionCode = versionCode;
        this.downloadUrl = downloadUrl;
    }

    static GitHubUpdates check(String repository, long installedVersion) throws IOException, JSONException {
        if (!REPOSITORY.matcher(repository).matches()) throw new IOException("Invalid GitHub repository");
        Request request = new Request.Builder()
                .url("https://api.github.com/repos/" + repository + "/releases/latest")
                .header("Accept", "application/vnd.github+json")
                .build();
        try (Response response = CLIENT.newCall(request).execute()) {
            if (!response.isSuccessful()) throw new IOException("GitHub HTTP " + response.code());
            try (okhttp3.ResponseBody body = response.peekBody(MAX_RESPONSE_BYTES + 1)) {
                if (body.contentLength() > MAX_RESPONSE_BYTES) throw new IOException("Release metadata too large");
                return parse(repository, installedVersion, new JSONObject(body.string()));
            }
        }
    }

    static GitHubUpdates parse(String repository, long installedVersion, JSONObject release)
            throws IOException, JSONException {
        String tag = release.getString("tag_name");
        Matcher match = TAG.matcher(tag);
        if (!match.matches()) throw new IOException("Unrecognized release tag");
        String version = match.group(1);
        long versionCode;
        try {
            versionCode = Long.parseLong(match.group(2));
        } catch (NumberFormatException invalid) {
            throw new IOException("Invalid release build number", invalid);
        }
        if (versionCode <= installedVersion) return null;
        String apkName = "My_OPDS_Books_" + version + ".apk";
        JSONArray assets = release.getJSONArray("assets");
        for (int i = 0; i < assets.length(); i++) {
            JSONObject asset = assets.getJSONObject(i);
            if (apkName.equals(asset.optString("name")) && "uploaded".equals(asset.optString("state"))) {
                return new GitHubUpdates(version, versionCode,
                        "https://github.com/" + repository + "/releases/download/" + tag + "/" + apkName);
            }
        }
        throw new IOException("Release APK missing");
    }

    void download(Context context) throws IOException, PackageManager.NameNotFoundException {
        File destination = UpdateApkProvider.apk(context);
        File partial = File.createTempFile("update-", ".apk", context.getCacheDir());
        try {
            OkHttpClient downloader = CLIENT.newBuilder().callTimeout(5, TimeUnit.MINUTES).build();
            Request request = new Request.Builder().url(downloadUrl).build();
            try (Response response = downloader.newCall(request).execute()) {
                if (!response.isSuccessful()) throw new IOException("APK HTTP " + response.code());
                long expected = response.body().contentLength();
                if (expected > MAX_APK_BYTES) throw new IOException("APK too large");
                try (InputStream input = response.body().byteStream();
                     FileOutputStream output = new FileOutputStream(partial)) {
                    long total = 0;
                    byte[] buffer = new byte[65536];
                    for (int count; (count = input.read(buffer)) != -1; ) {
                        total += count;
                        if (total > MAX_APK_BYTES) throw new IOException("APK too large");
                        output.write(buffer, 0, count);
                    }
                    if (expected >= 0 && total != expected) throw new IOException("Incomplete APK");
                }
            }
            PackageManager manager = context.getPackageManager();
            int flags = PackageManager.GET_SIGNING_CERTIFICATES;
            PackageInfo installed = manager.getPackageInfo(context.getPackageName(), flags);
            PackageInfo update = manager.getPackageArchiveInfo(partial.getPath(), flags);
            if (update == null || !installed.packageName.equals(update.packageName)
                    || update.getLongVersionCode() != versionCode || versionCode <= installed.getLongVersionCode()
                    || update.signingInfo == null || installed.signingInfo == null
                    || !Arrays.equals(installed.signingInfo.getApkContentsSigners(),
                                      update.signingInfo.getApkContentsSigners())) {
                throw new IOException("APK is not a matching signed update");
            }
            Files.move(partial.toPath(), destination.toPath(), StandardCopyOption.REPLACE_EXISTING);
        } finally {
            partial.delete();
        }
    }
}
