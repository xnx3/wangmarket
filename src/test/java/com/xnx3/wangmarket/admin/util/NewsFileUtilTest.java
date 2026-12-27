package com.xnx3.wangmarket.admin.util;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import com.xnx3.j2ee.vo.BaseVO;
import com.xnx3.wangmarket.admin.entity.Site;
import static org.junit.Assert.*;

public class NewsFileUtilTest {
    @Rule public TemporaryFolder folder = new TemporaryFolder();

    @Test
    public void cleanupSkipsInvalidNamesAndContinuesAfterOneFailure() throws Exception {
        Map<Integer, String> pages = new LinkedHashMap<>();
        pages.put(1, "../other");
        pages.put(2, "nested/file");
        for (int id = 3; id <= 10003; id++) {
            pages.put(id, "article-" + id);
        }
        AtomicInteger attempts = new AtomicInteger();
        StringBuilder errors = new StringBuilder();
        NewsFileUtil.remove(new Site(), pages, "测试站点", file -> {
            assertTrue(file.matches("article-[0-9]+[.]html"));
            if (attempts.incrementAndGet() == 2) {
                throw new IllegalStateException("权限不足");
            }
            return BaseVO.success();
        }, errors);
        assertEquals(10001, attempts.get());
        assertTrue(errors.toString().contains("测试站点 article-4.html"));
        assertTrue(errors.toString().contains("权限不足"));
    }

    @Test
    public void missingFileIsSuccessAndAttachmentAndOtherSiteArePreserved() throws Exception {
        Path root = folder.getRoot().toPath();
        Path site = folder.newFolder("123").toPath();
        Path other = folder.newFolder("124").toPath();
        Files.createFile(site.resolve("about.html"));
        Files.createFile(site.resolve("cover.jpg"));
        Files.createFile(other.resolve("about.html"));
        Files.createDirectory(site.resolve("folder.html"));
        String base = root.toString() + "/";
        for (int i = 0; i < 2; i++) {
            assertEquals(BaseVO.SUCCESS, NewsFileUtil.deleteLocal(base, "123/about.html").getResult());
        }
        assertEquals(BaseVO.FAILURE, NewsFileUtil.deleteLocal(base, "123/folder.html").getResult());
        assertFalse(Files.exists(site.resolve("about.html")));
        assertTrue(Files.exists(site.resolve("cover.jpg")));
        assertTrue(Files.exists(other.resolve("about.html")));
    }
}
