package com.xnx3.wangmarket.admin.service.impl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipFile;

import javax.imageio.ImageIO;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import com.jcraft.jsch.ChannelSftp;
import com.jcraft.jsch.SftpException;
import com.xnx3.j2ee.vo.BaseVO;
import com.xnx3.j2ee.vo.UploadFileVO;
import com.xnx3.wangmarket.admin.cache.TemplateCMS;
import com.xnx3.wangmarket.admin.cache.generateSite.GenerateHtmlInterface;
import com.xnx3.wangmarket.admin.entity.Site;
import com.xnx3.wangmarket.admin.service.impl.SeparatedSitePublisher.AttachmentType;

import cn.zvo.fileupload.framework.springboot.FileUpload;
import cn.zvo.fileupload.framework.springboot.FileUploadUtil;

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

	@Test
	public void domainIsRequiredOnlyForGeneration() throws Exception {
		Site site = new Site();
		site.setId(14);
		for (String domain : new String[] {null, "", " "}) {
			site.setBindDomain(domain);
			assertEquals("/mnt/wangmarket/site/14", SeparatedSitePublisher.deploymentDirectory(site));
			BaseVO result = SeparatedSitePublisher.publish(site, output -> {
				throw new AssertionError("未绑定域名时不应开始生成");
			});
			assertEquals(BaseVO.FAILURE, result.getResult());
			assertTrue(result.getInfo().contains("先绑定域名，再生成整站"));
		}
		site.setBindDomain(" EXAMPLE.COM ");
		assertEquals("/mnt/wangmarket/site/14", SeparatedSitePublisher.deploymentDirectory(site));
	}

	@Test
	public void cleansUpAnUnboundSitesGeneratedArticleInItsOwnDirectory() {
		Site site = new Site();
		site.setId(14);
		BaseVO result = SeparatedSitePublisher.deletePublishedPage(site, "42.html", path ->
				assertEquals("/mnt/wangmarket/site/14/42.html", path));
		assertEquals(BaseVO.SUCCESS, result.getResult());
	}

	@Test
	public void cloudFailureStopsServerCopyAndSuccessfulCopyPreservesAttachments() throws Exception {
		GenerateHtmlInterface failed = SeparatedSitePublisher.afterCloud((text, name) -> BaseVO.failure("上传失败"),
				(text, name) -> { throw new AssertionError("云端失败不应继续写入"); });
		assertEquals(BaseVO.FAILURE, failed.putStringFile("page", "index.html").getResult());
		Path pages = Files.createTempDirectory("pages");
		Path destination = Files.createTempDirectory("published");
		try {
			GenerateHtmlInterface writer = SeparatedSitePublisher.afterCloud((text, name) -> BaseVO.success(),
					(text, name) -> SeparatedSitePublisher.writePage(pages, text, name));
			assertEquals(BaseVO.SUCCESS, writer.putStringFile("中文", "index.html").getResult());
			Files.write(destination.resolve("photo.png"), new byte[] {42});
			SeparatedSitePublisher.copyPages(pages, destination);
			assertEquals("中文", new String(Files.readAllBytes(destination.resolve("index.html")), StandardCharsets.UTF_8));
			assertEquals(42, Files.readAllBytes(destination.resolve("photo.png"))[0]);
		} finally {
			com.xnx3.FileUtil.deleteDirectory(pages.toFile());
			com.xnx3.FileUtil.deleteDirectory(destination.toFile());
		}
	}

	@Test
	public void uploadsTheSiteMapToThePublishedDirectoryAndStopsAfterSuccess() {
		AtomicInteger attempts = new AtomicInteger();
		String sitemap = "<urlset><!-- 站点地图 --></urlset>";
		GenerateHtmlInterface writer = SeparatedSitePublisher.publishedFileWriter("/mnt/wangmarket/site/14", (content, path) -> {
			assertEquals("/mnt/wangmarket/site/14/sitemap.xml", path);
			assertEquals(sitemap, new String(content, StandardCharsets.UTF_8));
			if (attempts.incrementAndGet() == 1) {
				throw new IOException("连接中断");
			}
		});

		assertEquals(BaseVO.SUCCESS, writer.putStringFile(sitemap, "sitemap.xml").getResult());
		assertEquals(2, attempts.get());
	}

	@Test
	public void sitemapWriteThroughTemplateReportsTheLastFailureAfterThreeAttempts() {
		AtomicInteger attempts = new AtomicInteger();
		FileUpload original = FileUploadUtil.fileupload;
		TemplateCMS template;
		try {
			FileUploadUtil.fileupload = new FileUpload();
			template = new TemplateCMS(new Site(), false);
		} finally {
			FileUploadUtil.fileupload = original;
		}
		// 模拟整站发布后切换为远程写入器，沿用 sitemap 插件调用的写文件入口。
		template.setGenerateHtmlInterface(SeparatedSitePublisher.publishedFileWriter("/mnt/wangmarket/site/14",
				(content, path) -> {
					assertEquals("/mnt/wangmarket/site/14/sitemap.xml", path);
					throw new IOException("传输失败 " + attempts.incrementAndGet());
				}));

		IllegalStateException failure = assertThrows(IllegalStateException.class,
				() -> template.putStringFile("<urlset/>", "sitemap.xml"));
		assertEquals(3, attempts.get());
		assertTrue(failure.getMessage().contains("页面“sitemap.xml”写出失败"));
		assertTrue(failure.getMessage().contains("传输失败 3"));
	}

	@Test
	public void rejectsAPluginPathOutsideThePublishedDirectoryBeforeUpload() {
		GenerateHtmlInterface writer = SeparatedSitePublisher.publishedFileWriter("/mnt/wangmarket/site/14", (content, path) -> {
			throw new AssertionError("路径无效时不应尝试上传");
		});
		assertEquals(BaseVO.FAILURE, writer.putStringFile("<urlset/>", "../sitemap.xml").getResult());
	}

	@Test
	public void deletesTheActualHtmlFilenameUnderTheSiteId() {
		Site site = new Site();
		site.setId(14);
		site.setBindDomain("Example.COM");
		AtomicInteger deletes = new AtomicInteger();
		BaseVO result = SeparatedSitePublisher.deletePublishedPage(site, "custom-article.html", path -> {
			assertEquals("/mnt/wangmarket/site/14/custom-article.html", path);
			deletes.incrementAndGet();
		});
		assertEquals(BaseVO.SUCCESS, result.getResult());
		assertEquals(1, deletes.get());
	}

	@Test
	public void treatsAnAlreadyMissingPageAsCleanedUp() {
		Site site = new Site();
		site.setId(14);
		site.setBindDomain("example.com");
		BaseVO result = SeparatedSitePublisher.deletePublishedPage(site, "42.html", path -> {
			throw new SftpException(ChannelSftp.SSH_FX_NO_SUCH_FILE, "No such file");
		});
		assertEquals(BaseVO.SUCCESS, result.getResult());
	}

	@Test
	public void reportsTheReasonWhenSftpCannotDeleteThePage() {
		Site site = new Site();
		site.setId(14);
		site.setBindDomain("example.com");
		BaseVO result = SeparatedSitePublisher.deletePublishedPage(site, "42.html", path -> {
			throw new SftpException(ChannelSftp.SSH_FX_PERMISSION_DENIED, "Permission denied");
		});
		assertEquals(BaseVO.FAILURE, result.getResult());
		assertTrue(result.getInfo().contains("42.html"));
		assertTrue(result.getInfo().contains("Permission denied"));
	}

	@Test
	public void rejectsUnsafePageTargetsBeforeConnecting() {
		SeparatedSitePublisher.RemoteFileDelete delete = path -> {
			throw new AssertionError("编号或文件名无效时不应删除远程文件");
		};
		Site site = new Site();
		site.setBindDomain("../other-site");
		assertEquals(BaseVO.FAILURE, SeparatedSitePublisher.deletePublishedPage(site, "42.html", delete).getResult());

		site.setId(14);
		site.setBindDomain("example.com");
		for (String filename : new String[] {"../42.html", "nested/42.html", "*.html", "sitemap.xml"}) {
			assertEquals(BaseVO.FAILURE, SeparatedSitePublisher.deletePublishedPage(site, filename, delete).getResult());
		}
	}

	@Test
	public void syncsNewImagesUnderTheSiteIdAndKeepsTheLocalFile() throws Exception {
		String path = "site/14/news/20261212/插图.png";
		Path source = writeNewsImage(path);
		String url = SeparatedSitePublisher.syncUploadedAttachment(attachmentSite(), localRoot(), path, AttachmentType.IMAGE,
				(file, siteRoot, relativePath) -> {
					assertEquals(source, file);
					assertEquals("/mnt/wangmarket/site/14", siteRoot);
					assertEquals("fileupload/news/20261212/插图.png", relativePath);
				});
		assertEquals("http://example.com/fileupload/news/20261212/%E6%8F%92%E5%9B%BE.png", url);
		assertTrue(Files.isRegularFile(source));
	}

	@Test
	public void syncsUploadsFromTomcatFileUrlPath() throws IOException {
		String path = "site/14/news/20261212/photo.png";
		Path source = writeNewsImage(path);
		// Windows 上从 Tomcat 的文件 URL 取出的路径以 /C:/ 等开头，需与本地存储读取同一文件。
		String root = workspace.getRoot().toURI().getPath();
		String url = SeparatedSitePublisher.syncUploadedAttachment(attachmentSite(), root, path, AttachmentType.IMAGE,
				(file, siteRoot, relativePath) -> assertEquals(source, file));
		assertEquals("http://example.com/fileupload/news/20261212/photo.png", url);
	}

	@Test
	public void publishesEachSiteImageInItsOwnDirectory() throws IOException {
		for (String name : new String[] {"templateimage/logo.png", "carousel/banner.png",
				"column_icon/icon.png", "images/qr.jpg"}) {
			String path = "site/14/" + name;
			Path source = writeNewsImage(path);
			String url = SeparatedSitePublisher.syncUploadedAttachment(attachmentSite(), localRoot(), path, AttachmentType.IMAGE,
					(file, root, target) -> {
						assertEquals(source, file);
						assertEquals("/mnt/wangmarket/site/14", root);
						assertEquals("fileupload/" + name, target);
					});
			assertEquals("http://example.com/fileupload/" + name, url);
		}
	}

	@Test
	public void syncsEditorAttachmentsAndVideosToTheirPublicDirectories() throws IOException {
		assertPublicAttachment(AttachmentType.FILE, "file/说明.pdf");
		assertPublicAttachment(AttachmentType.FILE, "file/archive.zip");
		assertPublicAttachment(AttachmentType.VIDEO, "video/intro.mp4");
	}

	private void assertPublicAttachment(AttachmentType type, String name) throws IOException {
		String path = "site/14/news/" + name;
		Path source = workspace.getRoot().toPath().resolve(path);
		Files.createDirectories(source.getParent());
		Files.write(source, new byte[] {1, 2, 3});
		String url = SeparatedSitePublisher.syncUploadedAttachment(attachmentSite(), localRoot(), path, type,
				(file, root, target) -> {
					assertEquals(source, file);
					assertEquals("/mnt/wangmarket/site/14", root);
					assertEquals("fileupload/news/" + name, target);
				});
		assertEquals("http://example.com/fileupload/news/" + name, java.net.URLDecoder.decode(url, "UTF-8"));
		assertTrue(Files.isRegularFile(source));
	}

	@Test
	public void limitsEditorFilesToTheCurrentSiteAndMatchingUploadDirectory() throws IOException {
		for (String path : new String[] {"site/140/news/file/document.pdf", "site/14/news/document.pdf",
				"site/14/news/video/intro.mp4", "site/14/news/file/invalid.png"}) {
			Path file = workspace.getRoot().toPath().resolve(path);
			Files.createDirectories(file.getParent());
			Files.write(file, new byte[] {1, 2, 3});
			assertThrows(IOException.class, () -> SeparatedSitePublisher.syncUploadedAttachment(
					attachmentSite(), localRoot(), path, AttachmentType.FILE, (source, root, target) -> {
						throw new AssertionError("附件目录或图片格式不符合要求时不应上传");
					}));
		}
	}

	@Test
	public void preservesFailedUploadsAndOriginalStorageResults() {
		UploadFileVO failed = new UploadFileVO();
		failed.setBaseVO(UploadFileVO.FAILURE, "上传失败");
		assertEquals(null, SeparatedSitePublisher.syncUploadedImage(14, failed));
		assertEquals("上传失败", failed.getInfo());
		UploadFileVO stored = new UploadFileVO("logo.png", "site/14/templateimage/logo.png", "http://office.test/logo.png");
		// 无站点编号时直接沿用上传结果，使这个用例独立于运行测试的部署配置。
		assertEquals("logo.png", SeparatedSitePublisher.syncUploadedImage(0, stored));
		assertEquals("http://office.test/logo.png", stored.getUrl());
	}

	@Test
	public void refusesToSyncAnImageIfTheDomainWasUnboundAfterUpload() throws IOException {
		String path = "site/14/templateimage/logo.png";
		Path source = writeNewsImage(path);
		Site site = attachmentSite();
		site.setBindDomain("");
		IOException error = assertThrows(IOException.class, () -> SeparatedSitePublisher.syncUploadedAttachment(
				site, localRoot(), path, AttachmentType.IMAGE, (file, root, target) -> {
					throw new AssertionError("域名已解绑时不能向公网机上传图片");
				}));
		assertTrue(error.getMessage().contains("绑定域名"));
		assertTrue(Files.isRegularFile(source));
	}

	@Test
	public void refusesUploadsOutsideTheCurrentSitesImageDirectories() throws IOException {
		// 放入真实图片，确保拒绝原因是目录归属而非文件不存在。
		writeNewsImage("site/14/images/private.png");
		writeNewsImage("site/14/templateimage-other/logo.png");
		writeNewsImage("site/140/news/picture.png");
		for (String path : new String[] {"site/140/news/picture.png", "site/14/news/../private.png",
				"site/14/images/private.png", "site/14/templateimage-other/logo.png", "site/14/news/nonexistent.png"}) {
			assertThrows(IOException.class, () -> SeparatedSitePublisher.syncUploadedAttachment(
					attachmentSite(), localRoot(), path, AttachmentType.IMAGE, (file, root, target) -> {
						throw new AssertionError("文件归属或文件状态无效时不应连接公网机");
					}));
		}
	}

	@Test
	public void refusesFilesWhoseContentsOrSuffixDoNotMatchAPublicImage() throws IOException {
		String nonImage = "site/14/news/report.png";
		Path source = workspace.getRoot().toPath().resolve(nonImage);
		Files.createDirectories(source.getParent());
		Files.write(source, "正文".getBytes(StandardCharsets.UTF_8));
		String wrongFormat = "site/14/news/picture.jpeg";
		writeNewsImage(wrongFormat);
		for (String path : new String[] {nonImage, wrongFormat}) {
			IOException e = assertThrows(IOException.class, () -> SeparatedSitePublisher.syncUploadedAttachment(
					attachmentSite(), localRoot(), path, AttachmentType.IMAGE, (file, root, target) -> {
						throw new AssertionError("文件格式不符时不应上传");
					}));
			assertTrue(e.getMessage().contains("内容与后缀一致"));
		}
	}

	@Test
	public void reportsRemoteFailureAndPreservesTheLocalImage() throws IOException {
		String path = "site/14/news/picture.png";
		Path source = writeNewsImage(path);
		IOException e = assertThrows(IOException.class, () -> SeparatedSitePublisher.syncUploadedAttachment(
				attachmentSite(), localRoot(), path, AttachmentType.IMAGE, (file, root, target) -> {
					throw new SftpException(ChannelSftp.SSH_FX_PERMISSION_DENIED, "Permission denied");
				}));
		assertTrue(e.getMessage().contains("Permission denied"));
		assertTrue(Files.isRegularFile(source));
	}

	private Path writeNewsImage(String path) throws IOException {
		Path file = workspace.getRoot().toPath().resolve(path);
		Files.createDirectories(file.getParent());
		String format = path.endsWith(".jpg") ? "jpg" : "png";
		assertTrue(ImageIO.write(new BufferedImage(2, 2, BufferedImage.TYPE_INT_RGB), format, file.toFile()));
		return file;
	}

	private String localRoot() {
		return workspace.getRoot().getPath() + File.separator;
	}

	private Site attachmentSite() {
		Site site = new Site();
		site.setId(14);
		site.setBindDomain("Example.COM");
		return site;
	}
}
