package com.xnx3.wangmarket.admin.service.impl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipFile;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import com.xnx3.j2ee.vo.BaseVO;
import com.xnx3.wangmarket.admin.entity.Site;

public class SeparatedSitePublisherTest {
	@Rule
	public TemporaryFolder workspace = new TemporaryFolder();

	@Test
	public void archivesOnlyGeneratedPagesUnderTheirPublicPaths() throws Exception {
		Path root = workspace.getRoot().toPath();
		Path pages = workspace.newFolder("pages").toPath();
		Files.write(root.resolve("private-preview.html"), new byte[0]);
		String index = "<h1>网站首页</h1>";
		assertEquals(BaseVO.SUCCESS, SeparatedSitePublisher.writePage(pages, index, "index.html").getResult());
		assertEquals(BaseVO.SUCCESS,
				SeparatedSitePublisher.writePage(pages, "文章", "news/article.html").getResult());
		assertEquals(index, new String(Files.readAllBytes(pages.resolve("index.html")), StandardCharsets.UTF_8));

		try (ZipFile zip = new ZipFile(SeparatedSitePublisher.createArchive(pages, root).toFile())) {
			assertNotNull(zip.getEntry("index.html"));
			assertNotNull(zip.getEntry("news/article.html"));
			assertEquals(2, zip.size());
		}
	}

	@Test
	public void rejectsPagesOutsideThePublishingDirectory() throws IOException {
		Path pages = workspace.newFolder("pages").toPath();
		assertEquals(BaseVO.FAILURE,
				SeparatedSitePublisher.writePage(pages, "预览", "../private-preview.html").getResult());
		assertFalse(Files.exists(pages.getParent().resolve("private-preview.html")));
	}

	@Test
	public void refusesToArchiveASiteWithNoHomePage() throws IOException {
		Path pages = workspace.newFolder("pages").toPath();
		IOException failure = assertThrows(IOException.class,
				() -> SeparatedSitePublisher.createArchive(pages, pages.getParent()));
		assertTrue(failure.getMessage().contains("index.html"));
	}

	@Test
	public void refusesToGenerateForAnInvalidDomain() {
		Site site = new Site();
		site.setBindDomain("../preview");
		assertEquals(BaseVO.FAILURE, SeparatedSitePublisher.publish(site, output -> {
			throw new AssertionError("域名无效时不应开始生成");
		}).getResult());
	}
}
