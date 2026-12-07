package dev.praxis.foldchat;

import java.io.*;
import java.net.*;
import java.security.*;
import java.util.Locale;

/** Only a completely verified file is ever published under its GGUF name. */
final class ModelFiles {
    static final String REV = "85a51187d937d87d799be9a10fa30732ee31432c";
    static final String ROOT = "https://huggingface.co/unsloth/Qwen4-35B-A3B-GGUF/resolve/" + REV + "/UD-IQ2_XXS/";
    static final long[] LENGTH = {11876524128L, 11520258240L};
    static final String[] HASH = {
        "514843cfeff9b3d621db01b91ede4607b8796b2a3ad84a22120914bbc1cfa295",
        "419b93856e79a6f2338160d98d3b6b75042c57786af92c3010405b7b808dc4b4"
    };
    static final long TOTAL = LENGTH[0] + LENGTH[1];
    final File dir;
    private final String source;
    private final long[] lengths;
    private final String[] hashes;
    ModelFiles(File dir) { this(dir, ROOT, LENGTH, HASH); }
    ModelFiles(File dir, String source, long[] lengths, String[] hashes) {
        this.dir=dir; this.source=source; this.lengths=lengths; this.hashes=hashes;
    }
    File shard(int i) { return new File(dir, String.format(Locale.ROOT, "Qwen4-35B-A3B-UD-IQ2_XXS-%05d-of-00002.gguf", i+1)); }
    File part(int i) { return new File(dir, shard(i).getName() + ".part"); }
    boolean ready() { return shard(0).length() == lengths[0] && shard(1).length() == lengths[1]; }
    long present() {
        long n = 0;
        for (int i=0; i<2; i++) n += shard(i).length() == lengths[i] ? lengths[i] : Math.min(part(i).length(), lengths[i]);
        return n;
    }
    interface Progress { void update(String stage, long bytes) throws InterruptedIOException; }

    void install(Progress progress) throws Exception {
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("Cannot open model storage.");
        long needed = lengths[0] + lengths[1] - present() + 300_000_000L;
        if (dir.getUsableSpace() < needed) throw new IOException(String.format(Locale.US,
                "Free another %.1f GB and resume.", (needed - dir.getUsableSpace()) / 1e9));
        byte[] buffer = new byte[256 * 1024];
        for (int i=0; i<2; i++) {
            if (shard(i).length() == lengths[i]) continue;
            File temp = part(i);
            if (temp.length() > lengths[i]) java.nio.file.Files.delete(temp.toPath());
            long before = i == 0 ? 0 : lengths[0];
            String stage = "Downloading file " + (i+1) + " of 2";
            if (temp.length() < lengths[i]) {
                long offset = temp.length();
                progress.update(stage, before + offset);
                HttpURLConnection http = (HttpURLConnection)new URL(source + shard(i).getName() + "?download=true").openConnection();
                try {
                    http.setConnectTimeout(20_000);
                    http.setReadTimeout(30_000);
                    http.setRequestProperty("Accept-Encoding", "identity");
                    if (offset > 0) http.setRequestProperty("Range", "bytes=" + offset + "-");
                    int status = http.getResponseCode();
                    if (status != 200 && status != 206) throw new IOException("Download returned HTTP " + status + ". Tap Resume to retry.");
                    if (status == 206 && !("bytes " + offset + "-" + (lengths[i]-1) + "/" + lengths[i]).equals(http.getHeaderField("Content-Range")))
                        throw new IOException("The server returned an unexpected byte range. Tap Resume.");
                    if (status == 200) offset = 0;
                    try (InputStream in = http.getInputStream(); FileOutputStream out = new FileOutputStream(temp, offset != 0)) {
                        int n;
                        while ((n = in.read(buffer)) != -1) {
                            if (offset+n > lengths[i]) throw new IOException("The model file exceeds its published size.");
                            out.write(buffer, 0, n);
                            offset += n;
                            progress.update(stage, before + offset);
                        }
                        out.getFD().sync();
                    }
                } finally { http.disconnect(); }
            }
            if (temp.length() != lengths[i]) throw new IOException("Download interrupted. Tap Resume to continue.");
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            long checked = 0;
            try (InputStream in = new FileInputStream(temp)) {
                int n;
                while ((n = in.read(buffer)) != -1) {
                    digest.update(buffer, 0, n);
                    checked += n;
                    progress.update("Verifying file " + (i+1) + " of 2", before + checked);
                }
            }
            StringBuilder hex = new StringBuilder();
            for (byte b : digest.digest()) hex.append(String.format(Locale.ROOT, "%02x", b & 255));
            if (!hashes[i].contentEquals(hex)) {
                java.nio.file.Files.delete(temp.toPath());
                throw new IOException("Checksum mismatch on file " + (i+1) + ". Tap Resume to fetch it again.");
            }
            java.nio.file.Files.move(temp.toPath(), shard(i).toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        }
    }
}
