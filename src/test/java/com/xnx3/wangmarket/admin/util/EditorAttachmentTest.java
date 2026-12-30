package com.xnx3.wangmarket.admin.util;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/** 同一篇文章反复编辑和保存时，只有本站新上传的文件需要在两种地址之间切换。 */
public class EditorAttachmentTest {
    private static final String CDN = "//cdn.example.test:8080/site/42";
    private static final String PATH = "/fileupload/news/";

    @Test
    public void previewsImagesVideoAndDownloadsAndRestoresRootPaths() {
        String body = "<img src=\"" + PATH + "a.png\" _src='" + PATH + "a.png'>"
                + "<video poster='" + PATH + "cover.jpg'><source src='" + PATH + "video/a.mp4'></video>"
                + "<a href=\"" + PATH + "file/中文.pdf?download=1\">下载</a>";
        String preview = EditorAttachment.rewrite(body, CDN, true);
        assertEquals(body.replace(PATH, CDN + PATH), preview);
        assertEquals(preview, EditorAttachment.rewrite(preview, CDN, true));
        assertEquals(body, EditorAttachment.rewrite(preview, CDN, false));
        assertEquals(body, EditorAttachment.rewrite(body, CDN, false));
    }

    @Test
    public void leavesTextThirdPartyFilesOtherSitesAndOldUrlsAlone() {
        String body = "<p>src='" + PATH + "a.png'</p><img src='http:" + CDN + PATH + "a.png'>"
                + "<img src='//cdn.example.test:8080/site/43" + PATH + "a.png'>"
                + "<img src='https://other.test" + PATH + "a.png'>"
                + "<img data-src='" + PATH + "a.png'><a href='/other'>链接</a>";
        assertEquals(body, EditorAttachment.rewrite(body, CDN, true));
        assertEquals(body, EditorAttachment.rewrite(body, CDN, false));
    }
}
