package com.xnx3.wangmarket.admin.util;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import com.baidu.ueditor.ConfigManager;
import com.baidu.ueditor.define.ActionMap;
import com.baidu.ueditor.upload.StorageManager;
import com.xnx3.wangmarket.admin.service.impl.SeparatedSitePublisher.AttachmentType;

import cn.zvo.fileupload.FileUpload;
import cn.zvo.fileupload.storage.local.LocalStorage;
import cn.zvo.fileupload.vo.UploadFileVO;

public class UEditorActionEnterTest {
    @Rule
    public TemporaryFolder workspace = new TemporaryFolder();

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
    public void locatesEditorUploadInTheConfiguredAttachmentDirectory() throws IOException {
        // 使用编辑器实际的上传入口，附件目录与编辑器配置文件所在的目录分开。
        File root = workspace.newFolder("attachments");
        LocalStorage storage = new LocalStorage();
        storage.setLocalFilePath(root.getAbsolutePath() + File.separator);
        FileUpload uploader = new FileUpload();
        uploader.setStorage(storage);
        uploader.setDomain(DOMAIN + "wangmarket/");
        uploader.setAllowUploadSuffix("txt");

        String path = "site/14/news/file/manual.txt";
        byte[] content = "附件内容".getBytes(StandardCharsets.UTF_8);
        FileUpload original = ConfigManager.fileupload;
        try {
            ConfigManager.setFileUpload(uploader);
            UploadFileVO result = StorageManager.saveFileByInputStream(new ByteArrayInputStream(content), "/" + path);
            assertEquals(UploadFileVO.SUCCESS, result.getResult());
            assertEquals(uploader.getDomain() + path, result.getUrl());
            String relativePath = UEditorActionEnter.storagePath(result.getUrl(), uploader.getDomain());
            assertEquals(path, relativePath);
            assertArrayEquals(content, Files.readAllBytes(root.toPath().resolve(relativePath)));
        } finally {
            ConfigManager.setFileUpload(original);
        }
    }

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
