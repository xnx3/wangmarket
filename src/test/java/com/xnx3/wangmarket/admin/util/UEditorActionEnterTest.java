package com.xnx3.wangmarket.admin.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.IOException;

import org.json.JSONObject;
import org.junit.Test;
import com.baidu.ueditor.define.ActionMap;

public class UEditorActionEnterTest {
    @Test
    public void checksTheDomainForAllActionsThatWriteAttachments() {
        for (int type : new int[] {ActionMap.UPLOAD_IMAGE, ActionMap.UPLOAD_FILE,
                ActionMap.UPLOAD_VIDEO, ActionMap.UPLOAD_SCRAWL, ActionMap.CATCH_IMAGE}) {
            assertTrue(UEditorActionEnter.writesAttachment(type));
        }
        assertFalse(UEditorActionEnter.writesAttachment(ActionMap.CONFIG));
        assertFalse(UEditorActionEnter.writesAttachment(ActionMap.LIST_FILE));
    }

    private static final String DOMAIN = "http://office.test/";
    private static final String PATH = "site/14/news/20261212/picture.png";

    @Test
    public void preservesEditorFieldsAndReturnsThePublicUrl() {
        String publicUrl = "http://example.test/fileupload/news/20261212/picture.png";
        String response = UEditorActionEnter.syncImageResponse(success(DOMAIN + PATH), url -> {
            assertEquals(DOMAIN + PATH, url);
            return publicUrl;
        });
        JSONObject image = new JSONObject(response);
        assertEquals("SUCCESS", image.getString("state"));
        assertEquals("picture.png", image.getString("original"));
        assertEquals(publicUrl, image.getString("url"));
    }

    @Test
    public void stripsTheExactPrefixAlreadyAddedByTheLocalUploader() {
        assertEquals(PATH, UEditorActionEnter.imageStoragePath(DOMAIN + PATH, DOMAIN, ""));
        assertEquals(PATH, UEditorActionEnter.imageStoragePath(DOMAIN + "cdn/" + PATH, DOMAIN + "cdn/", ""));
        assertEquals(PATH, UEditorActionEnter.imageStoragePath(DOMAIN + "wangmarket" + PATH, DOMAIN, "wangmarket"));
        assertNull(UEditorActionEnter.imageStoragePath("http://other.test/" + PATH, DOMAIN, ""));
    }

    @Test
    public void handlesScrawlPathsWithoutMaskingConfiguredUploadPrefixes() {
        assertEquals(PATH, UEditorActionEnter.imageStoragePath("/" + PATH, DOMAIN, "editor/"));
        assertEquals(PATH, UEditorActionEnter.imageStoragePath("/editor/" + PATH, "/", "editor/"));
        assertEquals(PATH, UEditorActionEnter.imageStoragePath("//cdn.test/" + PATH, "//cdn.test/", ""));
        assertNull(UEditorActionEnter.imageStoragePath("//other.test/" + PATH, DOMAIN, ""));
        assertNull(UEditorActionEnter.imageStoragePath(null, DOMAIN, ""));
    }

    @Test
    public void preservesTheOriginalResponseWhenNoPublicUrlIsNeeded() {
        String response = success(DOMAIN + PATH);
        assertEquals(response, UEditorActionEnter.syncImageResponse(response, url -> url));
    }

    @Test
    public void preservesAnEditorUploadFailureWithoutSynchronizing() {
        String failure = new JSONObject().put("state", "不允许上传文件").toString();
        assertEquals(failure, UEditorActionEnter.syncImageResponse(failure, url -> {
            throw new AssertionError("文件未保存时不应同步");
        }));
    }

    @Test
    public void returnsAnEditorFailureWithoutAUrlWhenTheSyncFails() {
        String response = UEditorActionEnter.syncImageResponse(success(DOMAIN + PATH), url -> {
            throw new IOException("公网图片上传失败：Permission denied");
        });
        JSONObject error = new JSONObject(response);
        assertEquals("公网图片上传失败：Permission denied", error.getString("state"));
        assertFalse(error.has("url"));
    }

    private static String success(String url) {
        return new JSONObject().put("state", "SUCCESS").put("original", "picture.png").put("url", url).toString();
    }
}
