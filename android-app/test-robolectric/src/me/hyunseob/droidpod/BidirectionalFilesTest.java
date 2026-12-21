package me.hyunseob.droidpod;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.Manifest;
import android.app.AlertDialog;
import android.content.Intent;
import android.net.Uri;
import android.os.Environment;
import android.os.SystemClock;
import android.util.Base64;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowAlertDialog;
import org.robolectric.shadows.ShadowLooper;

/** End-to-end Android tests for bidirectional phone_files, binary LocalLink and Share Inbox. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33)
public class BidirectionalFilesTest {
    private static final byte[] PNG = java.util.Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=");
    private static final byte[] PDF = "%PDF-1.7\n1 0 obj<<>>endobj\n%%EOF\n".getBytes(StandardCharsets.UTF_8);

    @Before
    public void setUp() {
        TestApp.reset();
        PhoneAccessibilityService.instance = null;
    }

    @After
    public void tearDown() {
        GallerySave.setStoreForTest(null);
        GallerySave.setDownloadsStoreForTest(null);
        GallerySave.setFilesForTest(null);
        PhoneAccessibilityService.instance = null;
    }

    private static JSONObject rpc(JSONObject params) {
        return new RpcDispatcher(TestApp.app()).dispatch(
                "files", params, SystemClock.uptimeMillis() + 5000, "test", 0);
    }

    @Test
    public void writeGalleryAndDownloadsWithIdempotencyWithoutAccessibilityService() throws Exception {
        FakeGallery gallery = FakeGallery.install();
        FakeGallery downloads = new FakeGallery();
        GallerySave.setDownloadsStoreForTest(downloads);

        // AccessibilityService is null — phone_files write must still work.
        String sha = FileRules.sha256Hex(PNG);
        JSONObject req = new JSONObject()
                .put(RpcDispatcher.PARAM_CALLER_ID, "c1")
                .put("action", "write")
                .put("filename", "openchat-cover.png")
                .put("mime_type", "image/png")
                .put("destination", "gallery")
                .put("operation_id", "op-cover-1")
                .put("sha256", sha)
                .put("data_base64", Base64.encodeToString(PNG, Base64.NO_WRAP));

        JSONObject res = rpc(req);
        assertEquals("sent", res.getString("outcome"));
        assertEquals("gallery", res.getString("destination"));
        assertEquals("openchat-cover.png", res.getString("file_name"));
        assertEquals("Pictures/DroidPod/openchat-cover.png", res.getString("path"));
        assertEquals("image/png", res.getString("mime_type"));
        assertEquals(PNG.length, res.getInt("size_bytes"));
        assertTrue(res.getBoolean("verified"));
        assertTrue(res.getBoolean("published"));
        assertFalse(res.getBoolean("replayed"));
        assertEquals(1, gallery.inserts.size());
        assertArrayEquals(PNG, gallery.written.toByteArray());

        // Same client + same operation_id + same payload -> replayed, no second write.
        JSONObject replay = rpc(req);
        assertEquals("sent", replay.getString("outcome"));
        assertTrue(replay.getBoolean("replayed"));
        assertEquals(1, gallery.inserts.size());

        // Same client + same operation_id + different filename -> operation_id_conflict.
        JSONObject conflict = rpc(new JSONObject(req.toString()).put("filename", "other.png"));
        assertEquals("not_sent", conflict.getString("outcome"));
        assertEquals("operation_id_conflict", conflict.getString("error_code"));
        assertEquals(1, gallery.inserts.size());

        // Different client may reuse the same operation_id independently.
        JSONObject otherClient = rpc(new JSONObject(req.toString()).put(RpcDispatcher.PARAM_CALLER_ID, "c2"));
        assertEquals("sent", otherClient.getString("outcome"));
        assertFalse(otherClient.getBoolean("replayed"));
        assertEquals(2, gallery.inserts.size());

        // PDF to downloads succeeds in Download/DroidPod.
        JSONObject pdfRes = rpc(new JSONObject()
                .put(RpcDispatcher.PARAM_CALLER_ID, "c1")
                .put("action", "write")
                .put("filename", "invoice.pdf")
                .put("mime_type", "application/pdf")
                .put("destination", "downloads")
                .put("operation_id", "op-pdf-1")
                .put("data_base64", Base64.encodeToString(PDF, Base64.NO_WRAP)));
        assertEquals("sent", pdfRes.getString("outcome"));
        assertEquals("downloads", pdfRes.getString("destination"));
        assertEquals("Download/DroidPod/invoice.pdf", pdfRes.getString("path"));
        assertEquals(1, downloads.inserts.size());
        assertArrayEquals(PDF, downloads.written.toByteArray());
    }

    @Test
    public void binaryUploadCopyAndDownloadRoundTripWithClientIsolation() throws Exception {
        FakeGallery downloads = new FakeGallery();
        GallerySave.setDownloadsStoreForTest(downloads);

        byte[] meta = new JSONObject()
                .put("caller_id", "c1")
                .put("filename", "report.pdf")
                .put("mime_type", "application/pdf")
                .put("sha256", FileRules.sha256Hex(PDF))
                .toString().getBytes(StandardCharsets.UTF_8);
        LocalLink.Answer upAns = PhoneFiles.handleBinaryUpload(
                TestApp.app(), LocalLink.encodeFileFrame(meta, PDF));
        assertEquals(201, upAns.status);
        JSONObject upJson = new JSONObject(new String(upAns.body, StandardCharsets.UTF_8));
        String fileId = upJson.getString("file_id");
        assertTrue(fileId.startsWith("file_"));

        // c1 copies uploaded PDF to downloads.
        JSONObject copyRes = rpc(new JSONObject()
                .put(RpcDispatcher.PARAM_CALLER_ID, "c1")
                .put("action", "copy")
                .put("source", fileId)
                .put("destination", "downloads")
                .put("filename", "final-report.pdf"));
        assertEquals("sent", copyRes.getString("outcome"));
        assertEquals("Download/DroidPod/final-report.pdf", copyRes.getString("path"));
        assertEquals(1, downloads.inserts.size());

        // c1 cannot copy a PDF to gallery.
        JSONObject badDest = rpc(new JSONObject()
                .put(RpcDispatcher.PARAM_CALLER_ID, "c1")
                .put("action", "copy")
                .put("source", fileId)
                .put("destination", "gallery"));
        assertEquals("not_sent", badDest.getString("outcome"));
        assertEquals("invalid_file_type", badDest.getString("error_code"));

        // c2 cannot copy or download c1's uploaded handle.
        JSONObject otherCopy = rpc(new JSONObject()
                .put(RpcDispatcher.PARAM_CALLER_ID, "c2")
                .put("action", "copy")
                .put("source", fileId)
                .put("destination", "downloads"));
        assertEquals("file_id_not_found", otherCopy.getString("error_code"));

        LocalLink.Answer otherDl = PhoneFiles.handleBinaryDownload(
                TestApp.app(), null,
                new JSONObject().put("caller_id", "c2").put("file_id", fileId)
                        .toString().getBytes(StandardCharsets.UTF_8));
        assertEquals(404, otherDl.status);

        // c1 can download exact bytes back via binary download.
        LocalLink.Answer ownDl = PhoneFiles.handleBinaryDownload(
                TestApp.app(), null,
                new JSONObject().put("caller_id", "c1").put("file_id", fileId)
                        .toString().getBytes(StandardCharsets.UTF_8));
        assertEquals(200, ownDl.status);
        LocalLink.FileFrame frame = LocalLink.decodeFileFrame(ownDl.body);
        assertArrayEquals(PDF, frame.data);

        // Revoking c1 drops its handles immediately.
        FileTransferStore.shared().clearClient("c1");
        assertNull(FileTransferStore.shared().find("c1", fileId));
    }

    @Test
    public void inboxListGetMetadataAndOversizedFallback() throws Exception {
        long now = System.currentTimeMillis();
        InboxStore.Entry pdfEntry = InboxStore.add(TestApp.app(), "견적서.pdf", "application/pdf", PDF, now);
        assertTrue(pdfEntry.id.startsWith(InboxStore.PREFIX));

        byte[] largePdf = new byte[FileRules.MAX_INLINE_BYTES + 128];
        System.arraycopy(PDF, 0, largePdf, 0, PDF.length);
        for (int i = PDF.length; i < largePdf.length; i++) largePdf[i] = ' ';
        InboxStore.Entry bigEntry = InboxStore.add(TestApp.app(), "big.pdf", "application/pdf", largePdf, now + 1000);

        // List inbox returns newest first, supports query filter.
        JSONObject listed = rpc(new JSONObject()
                .put(RpcDispatcher.PARAM_CALLER_ID, "c1")
                .put("action", "list")
                .put("location", "inbox"));
        assertEquals("sent", listed.getString("outcome"));
        assertEquals(2, listed.getInt("count"));
        JSONArray files = listed.getJSONArray("files");
        assertEquals("big.pdf", files.getJSONObject(0).getString("filename"));
        assertEquals("견적서.pdf", files.getJSONObject(1).getString("filename"));

        JSONObject filtered = rpc(new JSONObject()
                .put(RpcDispatcher.PARAM_CALLER_ID, "c1")
                .put("action", "list")
                .put("location", "inbox")
                .put("query", "견적서"));
        assertEquals(1, filtered.getInt("count"));

        // Small inbox file returns inline Base64.
        JSONObject gotSmall = rpc(new JSONObject()
                .put(RpcDispatcher.PARAM_CALLER_ID, "c1")
                .put("action", "get")
                .put("file_id", pdfEntry.id));
        assertEquals("sent", gotSmall.getString("outcome"));
        assertArrayEquals(PDF, Base64.decode(gotSmall.getString("data_base64"), Base64.DEFAULT));
        assertEquals("/files/" + pdfEntry.id, gotSmall.getString("download_path"));

        // Large inbox file returns file_too_large with download_path, while metadata + binary download succeed.
        JSONObject gotBig = rpc(new JSONObject()
                .put(RpcDispatcher.PARAM_CALLER_ID, "c1")
                .put("action", "get")
                .put("file_id", bigEntry.id));
        assertEquals("not_sent", gotBig.getString("outcome"));
        assertEquals("file_too_large", gotBig.getString("error_code"));
        assertEquals("/files/" + bigEntry.id, gotBig.getString("download_path"));
        assertEquals(FileRules.MAX_INLINE_BYTES, gotBig.getInt("max_bytes"));

        JSONObject bigMeta = rpc(new JSONObject()
                .put(RpcDispatcher.PARAM_CALLER_ID, "c1")
                .put("action", "get")
                .put("file_id", bigEntry.id)
                .put("encoding", "metadata"));
        assertEquals("sent", bigMeta.getString("outcome"));
        assertFalse(bigMeta.has("data_base64"));
        assertEquals(largePdf.length, bigMeta.getInt("size_bytes"));

        LocalLink.Answer dl = PhoneFiles.handleBinaryDownload(
                TestApp.app(), null,
                new JSONObject().put("caller_id", "c1").put("file_id", bigEntry.id)
                        .toString().getBytes(StandardCharsets.UTF_8));
        assertEquals(200, dl.status);
        assertArrayEquals(largePdf, LocalLink.decodeFileFrame(dl.body).data);
    }

    @Test
    public void shareReceiverRequiresOwnerConfirmationBeforeAddingToInbox() throws Exception {
        Uri uri = Uri.parse("content://example.provider/doc/1");
        shadowOf(TestApp.app().getContentResolver()).registerInputStream(uri, new ByteArrayInputStream(PDF));

        Intent intent = new Intent(Intent.ACTION_SEND);
        intent.setType("application/pdf");
        intent.putExtra(Intent.EXTRA_STREAM, uri);

        ShareReceiverActivity activity = Robolectric.buildActivity(ShareReceiverActivity.class, intent)
                .create().start().resume().get();
        // Wait for background URI read and UI dialog posting.
        waitForDialog();
        AlertDialog dialog = ShadowAlertDialog.getLatestAlertDialog();
        assertNotNull("confirmation dialog must be shown on DroidPod UI", dialog);
        assertTrue("nothing is added before owner confirms", InboxStore.list(TestApp.app(), "", 10).isEmpty());

        // Tapping Cancel leaves inbox empty.
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).performClick();
        ShadowLooper.idleMainLooper();
        assertTrue(InboxStore.list(TestApp.app(), "", 10).isEmpty());
        assertTrue(activity.isFinishing());

        // Sharing again and tapping Add to Inbox commits the file.
        shadowOf(TestApp.app().getContentResolver()).registerInputStream(uri, new ByteArrayInputStream(PDF));
        ShareReceiverActivity activity2 = Robolectric.buildActivity(ShareReceiverActivity.class, intent)
                .create().start().resume().get();
        waitForDialog();
        AlertDialog dialog2 = ShadowAlertDialog.getLatestAlertDialog();
        assertNotNull(dialog2);
        dialog2.getButton(AlertDialog.BUTTON_POSITIVE).performClick();
        waitForInboxCount(1);
        for (int i = 0; i < 50 && !activity2.isFinishing(); i++) {
            ShadowLooper.idleMainLooper();
            Thread.sleep(10);
        }
        ShadowLooper.idleMainLooper();
        List<InboxStore.Entry> entries = InboxStore.list(TestApp.app(), "", 10);
        assertEquals(1, entries.size());
        assertEquals("application/pdf", entries.get(0).mimeType);
        assertEquals(PDF.length, entries.get(0).sizeBytes);
        assertTrue(activity2.isFinishing());
    }

    @Test
    @Config(sdk = 28)
    public void android9DownloadsCollisionNeverOverwritesExistingFile() throws Exception {
        FakeGallery downloads = new FakeGallery();
        GallerySave.setDownloadsStoreForTest(downloads);
        shadowOf(TestApp.app()).grantPermissions(Manifest.permission.WRITE_EXTERNAL_STORAGE);

        File dlDir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                GallerySave.ALBUM);
        File[] existing = dlDir.listFiles();
        for (File f : existing == null ? new File[0] : existing) f.delete();
        dlDir.delete();

        byte[] firstPdf = "%PDF-1.7\nfirst\n%%EOF\n".getBytes(StandardCharsets.UTF_8);
        byte[] secondPdf = "%PDF-1.7\nsecond\n%%EOF\n".getBytes(StandardCharsets.UTF_8);

        JSONObject r1 = rpc(new JSONObject()
                .put(RpcDispatcher.PARAM_CALLER_ID, "c1")
                .put("action", "write")
                .put("filename", "invoice.pdf")
                .put("mime_type", "application/pdf")
                .put("destination", "downloads")
                .put("operation_id", "a9-1")
                .put("data_base64", Base64.encodeToString(firstPdf, Base64.NO_WRAP)));
        assertEquals("sent", r1.getString("outcome"));
        assertEquals("invoice.pdf", r1.getString("file_name"));

        JSONObject r2 = rpc(new JSONObject()
                .put(RpcDispatcher.PARAM_CALLER_ID, "c1")
                .put("action", "write")
                .put("filename", "invoice.pdf")
                .put("mime_type", "application/pdf")
                .put("destination", "downloads")
                .put("operation_id", "a9-2")
                .put("data_base64", Base64.encodeToString(secondPdf, Base64.NO_WRAP)));
        assertEquals("sent", r2.getString("outcome"));
        assertEquals("invoice-1.pdf", r2.getString("file_name"));

        // Verify original invoice.pdf was NOT overwritten.
        File orig = new File(dlDir, "invoice.pdf");
        assertTrue(orig.isFile());
        assertEquals(firstPdf.length, orig.length());
        File second = new File(dlDir, "invoice-1.pdf");
        assertTrue(second.isFile());
        assertEquals(secondPdf.length, second.length());
    }

    @Test
    public void screenshotCopySharesOperationIdIdempotencyAndReplaysAfterExpiry() throws Exception {
        FakeGallery gallery = FakeGallery.install();
        PhoneAccessibilityService service = Robolectric.buildService(PhoneAccessibilityService.class).create().get();
        PhoneAccessibilityService.instance = service;
        byte[] jpeg = {(byte) 0xff, (byte) 0xd8, (byte) 0xff, 1, 2, 3, (byte) 0xff, (byte) 0xd9};
        String shotId = service.images.put("c1", jpeg, System.currentTimeMillis());
        assertNotNull(shotId);

        // First copy with operation_id succeeds.
        JSONObject first = rpc(new JSONObject()
                .put(RpcDispatcher.PARAM_CALLER_ID, "c1")
                .put("action", "copy")
                .put("source", shotId)
                .put("destination", "gallery")
                .put("operation_id", "shot-op-1"));
        assertEquals("sent", first.getString("outcome"));
        assertEquals("shot-op-1", first.getString("operation_id"));
        assertFalse(first.getBoolean("replayed"));
        assertEquals(1, gallery.inserts.size());

        // Reusing operation_id for a different write returns operation_id_conflict.
        JSONObject conflict = rpc(new JSONObject()
                .put(RpcDispatcher.PARAM_CALLER_ID, "c1")
                .put("action", "write")
                .put("filename", "other.png")
                .put("mime_type", "image/png")
                .put("destination", "gallery")
                .put("operation_id", "shot-op-1")
                .put("data_base64", Base64.encodeToString(PNG, Base64.NO_WRAP)));
        assertEquals("not_sent", conflict.getString("outcome"));
        assertEquals("operation_id_conflict", conflict.getString("error_code"));

        // Even after screenshot handles are cleared/expired, retrying with same operation_id replays.
        service.images.clear();
        JSONObject replay = rpc(new JSONObject()
                .put(RpcDispatcher.PARAM_CALLER_ID, "c1")
                .put("action", "copy")
                .put("source", shotId)
                .put("destination", "gallery")
                .put("operation_id", "shot-op-1"));
        assertEquals("sent", replay.getString("outcome"));
        assertTrue(replay.getBoolean("replayed"));
        assertEquals(first.getString("file_name"), replay.getString("file_name"));
        assertEquals(1, gallery.inserts.size());
    }

    @Test
    public void inboxPreservesCorruptIndexAndCleansOrphans() throws Exception {
        File inboxDir = InboxStore.dir(TestApp.app());
        assertTrue(inboxDir.isDirectory() || inboxDir.mkdirs());
        File index = new File(inboxDir, "index.json");
        try (FileOutputStream out = new FileOutputStream(index)) {
            out.write("{corrupt-json".getBytes(StandardCharsets.UTF_8));
        }
        // Attempting to add when index is unreadable must fail and leave existing index untouched.
        boolean threw = false;
        try {
            InboxStore.add(TestApp.app(), "new.pdf", "application/pdf", PDF);
        } catch (Exception e) {
            threw = true;
        }
        assertTrue("corrupt index must reject writes instead of overwriting", threw);
        assertTrue(index.isFile());
        assertEquals("{corrupt-json".length(), index.length());

        // After clearing, orphan .tmp/.bin files are cleaned up on next load.
        InboxStore.clear(TestApp.app());
        InboxStore.Entry kept = InboxStore.add(TestApp.app(), "ok.pdf", "application/pdf", PDF);
        File orphanBin = new File(inboxDir, "inbox_orphan.bin");
        File orphanTmp = new File(inboxDir, "stale.tmp");
        assertTrue(orphanBin.createNewFile());
        assertTrue(orphanTmp.createNewFile());

        List<InboxStore.Entry> list = InboxStore.list(TestApp.app(), "", 10);
        assertEquals(1, list.size());
        assertEquals(kept.id, list.get(0).id);
        assertFalse("orphan .bin should be cleaned", orphanBin.exists());
        assertFalse("orphan .tmp should be cleaned", orphanTmp.exists());
    }

    @Test
    public void listAndGetDoNotPolluteInputJournal() throws Exception {
        InboxStore.Entry entry = InboxStore.add(TestApp.app(), "memo.pdf", "application/pdf", PDF);
        JSONObject beforeStatus = new RpcDispatcher(TestApp.app()).dispatch(
                "status", new JSONObject(), SystemClock.uptimeMillis() + 5000, "test", 0);
        int beforeCount = beforeStatus.optJSONArray("last_actions") == null
                ? 0 : beforeStatus.getJSONArray("last_actions").length();

        JSONObject listed = rpc(new JSONObject()
                .put(RpcDispatcher.PARAM_CALLER_ID, "c1")
                .put("action", "list")
                .put("location", "inbox"));
        assertEquals("sent", listed.getString("outcome"));

        JSONObject meta = rpc(new JSONObject()
                .put(RpcDispatcher.PARAM_CALLER_ID, "c1")
                .put("action", "get")
                .put("file_id", entry.id)
                .put("encoding", "metadata"));
        assertEquals("sent", meta.getString("outcome"));

        JSONObject afterStatus = new RpcDispatcher(TestApp.app()).dispatch(
                "status", new JSONObject(), SystemClock.uptimeMillis() + 5000, "test", 0);
        int afterCount = afterStatus.optJSONArray("last_actions") == null
                ? 0 : afterStatus.getJSONArray("last_actions").length();
        assertEquals("list/get must not append to the input journal", beforeCount, afterCount);
    }

    private static void waitForDialog() throws InterruptedException {
        for (int i = 0; i < 50; i++) {
            ShadowLooper.idleMainLooper();
            if (ShadowAlertDialog.getLatestAlertDialog() != null
                    && ShadowAlertDialog.getLatestAlertDialog().isShowing()) {
                return;
            }
            Thread.sleep(20);
        }
    }

    private static void waitForInboxCount(int expected) throws InterruptedException {
        for (int i = 0; i < 50; i++) {
            ShadowLooper.idleMainLooper();
            if (InboxStore.list(TestApp.app(), "", 10).size() >= expected) return;
            Thread.sleep(20);
        }
    }
}
