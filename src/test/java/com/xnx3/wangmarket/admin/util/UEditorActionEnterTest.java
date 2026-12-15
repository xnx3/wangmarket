package com.xnx3.wangmarket.admin.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;

import java.io.IOException;

import org.json.JSONObject;
import org.junit.Test;
import com.baidu.ueditor.define.ActionMap;
import com.xnx3.wangmarket.admin.service.impl.SeparatedSitePublisher.AttachmentType;

public class UEditorActionEnterTest {
    @Test
    public void choosesTheUploadTypeForActionsThatWriteAttachments() {
        assertEquals(AttachmentType.IMAGE, UEditorActionEnter.attachmentType(ActionMap.UPLOAD_IMAGE));
        assertEquals(AttachmentType.IMAGE, UEditorActionEnter.attachmentType(ActionMap.CATCH_IMAGE));
        assertEquals(AttachmentType.FILE, UEditorActionEnter.attachmentType(ActionMap.UPLOAD_FILE));
        assertEquals(AttachmentType.VIDEO, UEditorActionEnter.attachmentType(ActionMap.UPLOAD_VIDEO));
        assertNull(UEditorActionEnter.attachmentType(ActionMap.UPLOAD_SCRAWL));
        assertNull(UEditorActionEnter.attachmentType(ActionMap.CONFIG));
        assertNull(UEditorActionEnter.attachmentType(ActionMap.LIST_FILE));
    }

    private static final String DOMAIN = "http://office.test/";
    private static final String PATH = "site/14/news/20261212/picture.png";

    @Test
    public void preservesEditorFieldsAndReturnsThePublicUrl() {
        String publicUrl = "http://example.test/fileupload/news/20261212/picture.png";
        String response = UEditorActionEnter.syncUploadResponse(success(DOMAIN + PATH), url -> {
            assertEquals(DOMAIN + PATH, url);
            return publicUrl;
        });
        JSONObject image = new JSONObject(response);
        assertEquals("SUCCESS", image.getString("state"));
        assertEquals("picture.png", image.getString("original"));
        assertEquals(publicUrl, image.getString("url"));
    }

    @Test
    public void replacesOnlyTheUrlForEditorFilesAndVideos() {
        for (String name : new String[] {"file/123.pdf", "video/456.mp4"}) {
            String publicUrl = "http://example.test/fileupload/news/" + name;
            String suffix = name.substring(name.lastIndexOf('.'));
            JSONObject saved = new JSONObject().put("state", "SUCCESS").put("original", "介绍" + suffix)
                    .put("type", suffix).put("size", "1234").put("url", DOMAIN + "site/14/news/" + name);
            String response = UEditorActionEnter.syncUploadResponse(saved.toString(), url -> publicUrl);
            JSONObject uploaded = new JSONObject(response);
            assertEquals("SUCCESS", uploaded.getString("state"));
            assertEquals(publicUrl, uploaded.getString("url"));
            assertEquals("介绍" + suffix, uploaded.getString("original"));
            assertEquals(suffix, uploaded.getString("type"));
            assertEquals("1234", uploaded.getString("size"));
        }
    }

    @Test
    public void stripsTheExactPrefixAlreadyAddedByTheLocalUploader() {
        assertEquals(PATH, UEditorActionEnter.storagePath(DOMAIN + PATH, DOMAIN));
        assertEquals(PATH, UEditorActionEnter.storagePath(DOMAIN + "cdn/" + PATH, DOMAIN + "cdn/"));
        assertEquals(PATH, UEditorActionEnter.storagePath(DOMAIN + "wangmarket/" + PATH, DOMAIN + "wangmarket/"));
        assertNull(UEditorActionEnter.storagePath("http://other.test/" + PATH, DOMAIN));
        assertNull(UEditorActionEnter.storagePath(DOMAIN + PATH, null));
    }

    @Test
    public void preservesTheOriginalResponseWhenNoPublicUrlIsNeeded() {
        String response = success(DOMAIN + PATH);
        assertEquals(response, UEditorActionEnter.syncUploadResponse(response, url -> url));
    }

    @Test
    public void preservesAnEditorUploadFailureWithoutSynchronizing() {
        String failure = new JSONObject().put("state", "不允许上传文件").toString();
        assertEquals(failure, UEditorActionEnter.syncUploadResponse(failure, url -> {
            throw new AssertionError("文件未保存时不应同步");
        }));
    }

    @Test
    public void returnsAnEditorFailureWithoutAUrlWhenTheSyncFails() {
        String response = UEditorActionEnter.syncUploadResponse(success(DOMAIN + PATH), url -> {
            throw new IOException("公网附件上传失败：Permission denied");
        });
        JSONObject error = new JSONObject(response);
        assertEquals("公网附件上传失败：Permission denied", error.getString("state"));
        assertFalse(error.has("url"));
    }

    private static String success(String url) {
        return new JSONObject().put("state", "SUCCESS").put("original", "picture.png").put("url", url).toString();
    }
}
