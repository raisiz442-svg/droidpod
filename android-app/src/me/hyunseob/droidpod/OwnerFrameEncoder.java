package me.hyunseob.droidpod;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Picture;
import android.graphics.Rect;
import android.util.Base64;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.security.MessageDigest;
import java.util.Arrays;
import org.json.JSONObject;

/** One owner stream capture. Only tile hashes survive delivery. */
final class OwnerFrameEncoder {
    // Align patch edges to JPEG MCU boundaries, including 4:2:0 chroma.
    private static final int TILE = 64;
    private final byte[][] base;
    private final boolean crop;
    byte[][] hashes;

    OwnerFrameEncoder(byte[][] base, boolean crop) {
        this.base = base;
        this.crop = crop;
    }

    /** Rasterize a hardware-backed picture at viewer resolution before readback. */
    static Bitmap downsample(Bitmap hw, Screenshot shot) {
        Picture picture = new Picture();
        Canvas canvas = picture.beginRecording(shot.width, shot.height);
        canvas.drawBitmap(hw, null, new Rect(0, 0, shot.width, shot.height),
                new Paint(Paint.FILTER_BITMAP_FLAG));
        picture.endRecording();
        return Bitmap.createBitmap(picture, shot.width, shot.height, Bitmap.Config.ARGB_8888);
    }

    Screenshot.Encoded encode(Bitmap source, Screenshot shot, int quality) throws Exception {
        Bitmap image = source.getWidth() == shot.width && source.getHeight() == shot.height
                ? source : Bitmap.createScaledBitmap(source, shot.width, shot.height, true);
        try {
            return encodeScaled(image, shot, quality);
        } finally {
            if (image != source) image.recycle();
        }
    }

    private Rect changedBounds(Bitmap image) throws Exception {
        int width = image.getWidth(), height = image.getHeight();
        // One pair of tile buffers per frame, independent of screen size. Pack
        // edge tiles tightly so stale padding can never affect a digest.
        int[] pixels = new int[TILE * TILE];
        ByteBuffer bytes = ByteBuffer.allocate(pixels.length * Integer.BYTES).order(ByteOrder.nativeOrder());
        IntBuffer colors = bytes.asIntBuffer();
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        hashes = new byte[((height + TILE - 1) / TILE) * ((width + TILE - 1) / TILE)][];
        Rect changed = new Rect();
        int i = 0;
        for (int y = 0; y < height; y += TILE) {
            int h = Math.min(TILE, height - y);
            for (int x = 0; x < width; x += TILE) {
                int w = Math.min(TILE, width - x);
                image.getPixels(pixels, 0, w, x, y, w, h);
                colors.clear();
                colors.put(pixels, 0, w * h);
                digest.update(bytes.array(), 0, w * h * Integer.BYTES);
                hashes[i] = digest.digest();
                if (base == null || base.length != hashes.length || !Arrays.equals(base[i], hashes[i])) {
                    changed.union(crop ? x : 0, y, crop ? x + w : width, y + h);
                }
                i++;
            }
        }
        return changed;
    }

    private Screenshot.Encoded encodeScaled(Bitmap image, Screenshot shot, int quality) throws Exception {
        int width = image.getWidth(), height = image.getHeight();
        Rect changed = changedBounds(image);
        JSONObject out = new JSONObject().put("image_width", width).put("image_height", height)
                .put("screenshot_id", shot.id);
        if (changed.isEmpty()) {
            return new Screenshot.Encoded(out.put("ok", true).put("unchanged", true), null);
        }
        Bitmap region = image;
        if (changed.width() < width || changed.height() < height) {
            out.put("patch_y", changed.top).put("patch_height", changed.height());
            if (changed.width() < width) {
                out.put("patch_x", changed.left).put("patch_width", changed.width());
            }
            region = Bitmap.createBitmap(image, changed.left, changed.top, changed.width(), changed.height());
        }
        try {
            ByteArrayOutputStream jpeg = new ByteArrayOutputStream();
            if (!region.compress(Bitmap.CompressFormat.JPEG, quality, jpeg)) {
                throw new IllegalStateException("Owner JPEG encoding failed");
            }
            byte[] bytes = jpeg.toByteArray();
            return new Screenshot.Encoded(out.put("base64", Base64.encodeToString(bytes, Base64.NO_WRAP)), bytes);
        } finally {
            if (region != image) region.recycle();
        }
    }
}
