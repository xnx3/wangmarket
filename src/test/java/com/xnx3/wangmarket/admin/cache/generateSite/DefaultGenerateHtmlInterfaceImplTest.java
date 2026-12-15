package com.xnx3.wangmarket.admin.cache.generateSite;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import com.xnx3.j2ee.vo.BaseVO;
import com.xnx3.wangmarket.admin.entity.Site;

import cn.zvo.fileupload.framework.springboot.FileUpload;
import cn.zvo.fileupload.framework.springboot.FileUploadUtil;
import cn.zvo.fileupload.storage.local.LocalStorage;

public class DefaultGenerateHtmlInterfaceImplTest {
	@Rule
	public TemporaryFolder workspace = new TemporaryFolder();

	@Test
	public void writesHomepageAndSitemapForAnUnboundSiteAndOverwritesTheSitemap() throws Exception {
		DefaultGenerateHtmlInterfaceImpl writer = localWriter();
		Path siteRoot = workspace.getRoot().toPath().resolve("site/42");

		String home = "<h1>网站首页</h1>";
		assertEquals(BaseVO.SUCCESS, writer.putStringFile(home, "index.html").getResult());
		assertEquals(BaseVO.SUCCESS, writer.putStringFile("<urlset><!-- 旧站点地图 --></urlset>", "sitemap.xml").getResult());
		assertEquals(BaseVO.SUCCESS, writer.putStringFile("<urlset/>", "sitemap.xml").getResult());
		assertArrayEquals(home.getBytes(StandardCharsets.UTF_8), Files.readAllBytes(siteRoot.resolve("index.html")));
		assertArrayEquals("<urlset/>".getBytes(StandardCharsets.UTF_8), Files.readAllBytes(siteRoot.resolve("sitemap.xml")));
	}

	@Test
	public void canWriteAgainAfterAFailedSitemapWrite() throws Exception {
		DefaultGenerateHtmlInterfaceImpl writer = localWriter();
		Path sitemap = workspace.getRoot().toPath().resolve("site/42/sitemap.xml");
		// 同名目录模拟实际的磁盘写入失败，不依赖不同操作系统的文件权限。
		Files.createDirectories(sitemap);

		assertEquals(BaseVO.FAILURE, writer.putStringFile("<urlset/>", "sitemap.xml").getResult());
		Files.delete(sitemap);
		assertEquals(BaseVO.SUCCESS, writer.putStringFile("<urlset/>", "sitemap.xml").getResult());
	}

	private DefaultGenerateHtmlInterfaceImpl localWriter() {
		LocalStorage storage = new LocalStorage();
		storage.setLocalFilePath(workspace.getRoot().getAbsolutePath() + File.separator);
		FileUpload upload = new FileUpload();
		upload.setStorage(storage);
		Site site = new Site();
		site.setId(42);

		FileUpload original = FileUploadUtil.fileupload;
		try {
			FileUploadUtil.fileupload = upload;
			return new DefaultGenerateHtmlInterfaceImpl(site);
		} finally {
			FileUploadUtil.fileupload = original;
		}
	}
}
