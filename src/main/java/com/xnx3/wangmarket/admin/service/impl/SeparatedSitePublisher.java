package com.xnx3.wangmarket.admin.service.impl;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.Iterator;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.logging.Level;
import java.util.logging.Logger;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;

import org.springframework.web.util.UriComponentsBuilder;
import org.springframework.web.util.HtmlUtils;

import com.jcraft.jsch.ChannelExec;
import com.jcraft.jsch.ChannelSftp;
import com.jcraft.jsch.JSch;
import com.jcraft.jsch.JSchException;
import com.jcraft.jsch.Session;
import com.jcraft.jsch.SftpATTRS;
import com.jcraft.jsch.SftpException;
import com.xnx3.FileUtil;
import com.xnx3.ZipUtil;
import com.xnx3.j2ee.util.AttachmentUtil;
import com.xnx3.j2ee.util.SpringUtil;
import com.xnx3.j2ee.vo.BaseVO;
import com.xnx3.j2ee.vo.UploadFileVO;
import com.xnx3.wangmarket.admin.cache.generateSite.GenerateHtmlInterface;
import com.xnx3.wangmarket.admin.entity.Site;
import com.xnx3.wangmarket.admin.util.DomainUtil;
import com.xnx3.wangmarket.admin.util.SitePageUtil;
import com.xnx3.wangmarket.admin.vo.GenerateSiteVO;
import com.xnx3.wangmarket.system.PublishConfig;
import com.xnx3.wangmarket.system.PublishUtil;

import cn.zvo.fileupload.StorageInterface;
import cn.zvo.fileupload.storage.local.LocalStorage;

/**
 * 分离部署下的整站发布及公网文件维护。沿用 SEO 的 SSH 登录配置和站点目录布局。
 */
public final class SeparatedSitePublisher {
	private static final Logger LOGGER = Logger.getLogger(SeparatedSitePublisher.class.getName());
	public static final String WEB_ROOT = "/mnt/wangmarket/site/";
	private static final String ARCHIVE_NAME = "html.zip";
	static final int CONNECT_TIMEOUT = 15_000;
	private static final int COMMAND_TIMEOUT = 120_000;
	private static final int FILE_UPLOAD_ATTEMPTS = 3;
	private static final Object[] SITE_LOCKS = new Object[64];
	static {
		Arrays.setAll(SITE_LOCKS, index -> new Object());
	}

	private SeparatedSitePublisher() {
	}

	/**
	 * 先完成整站生成，再连接公网机。生成或部署失败时沿用后台原有的失败响应。
	 */
	static GenerateSiteVO publish(Site site, Function<GenerateHtmlInterface, GenerateSiteVO> generate) {
		return publish(site, null, generate);
	}

	/** 云端写入器由原有存储插件提供。本次临时目录只收集已上传成功的最终内容。 */
	static GenerateSiteVO publish(Site site, GenerateHtmlInterface cloud,
			Function<GenerateHtmlInterface, GenerateSiteVO> generate) {
		String domainError = PublishUtil.getDomainError(site, "生成整站");
		if (domainError != null) {
			return failure(domainError);
		}
		boolean remote = PublishUtil.getPublishType(null) == PublishUtil.TYPE_SEO;
		boolean uploaded = false;
		Path workspace = null;
		try {
			String target = deploymentDirectory(site);
			// 生成前检查公网机配置，等页面打包完成后再建立 SSH 连接。
			Session session = remote ? newSession() : null;
			// 每次生成使用独立目录，压缩包只包含本次生成的页面。
			workspace = Files.createTempDirectory("wangmarket-publish-");
			Path pages = Files.createDirectory(workspace.resolve("pages"));
			GenerateSiteVO result = generate.apply(afterCloud(cloud, (text, path) -> writePage(pages, text, path)));
			if (result.getResult() == BaseVO.FAILURE) {
				return result;
			}
			uploaded = cloud != null;
			GenerateHtmlInterface server;
			if (remote) {
				Path archive = createArchive(pages, workspace);
				deploy(session, target, archive);
				server = publishedFileWriter(target, SeparatedSitePublisher::uploadPublishedFile);
			} else {
				Path directory = new File(target).toPath();
				copyPages(pages, directory);
				server = (text, path) -> writePage(directory, text, path);
			}
			// 发布后的站点地图等文件使用同一顺序，此时临时目录已无需保留。
			result.getTemplate().setGenerateHtmlInterface(afterCloud(cloud, server));
			return result;
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return failure("整站发布已中断");
		} catch (Exception e) {
			LOGGER.log(Level.SEVERE, "站点 " + site.getId() + " 整站发布失败", e);
			String reason = HtmlUtils.htmlEscape(String.valueOf(e.getMessage()));
			return failure(uploaded ? "云端上传成功，网站服务器发布失败（" + reason + "）。请检查后重新生成整站。"
					: "整站发布失败：" + reason);
		} finally {
			if (workspace != null) {
				FileUtil.deleteDirectory(workspace.toFile());
			}
		}
	}

	/** 网站文件始终归属编号目录。解绑最后一个域名后仍允许清理已发布的页面。 */
	static String deploymentDirectory(Site site) throws IOException {
		if (site.getId() == null || site.getId() <= 0) {
			throw new IOException("站点编号无效");
		}
		return WEB_ROOT + site.getId();
	}

	/** 只创建缺少的目录，重复建站或补建时保留原文件。 */
	static BaseVO createDirectory(Site site) {
		try {
			String target = deploymentDirectory(site);
			if (PublishUtil.getPublishType(null) == PublishUtil.TYPE_SEO) {
				runRemoteCommand("mkdir -p -- " + target + " && test ! -L " + target + " && test -w " + target,
						"创建网站目录 " + target, new byte[0]);
			} else {
				Path directory = Files.createDirectories(new File(target).toPath());
				if (Files.isSymbolicLink(directory) || !Files.isWritable(directory)) {
					throw new IOException("网站目录不可写或为符号链接：" + target);
				}
			}
			return BaseVO.success();
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return BaseVO.failure("创建网站目录已中断");
		} catch (IOException | JSchException e) {
			return BaseVO.failure("创建网站目录失败：" + HtmlUtils.htmlEscape(String.valueOf(e.getMessage())));
		}
	}

	/** 两个目标复用同一份内容，云端单页失败时立即交给模板原有的错误处理。 */
	static GenerateHtmlInterface afterCloud(GenerateHtmlInterface cloud, GenerateHtmlInterface server) {
		if (cloud == null) {
			return server;
		}
		return (text, path) -> {
			BaseVO result = cloud.putStringFile(text, path);
			if (result == null || result.getResult() != BaseVO.SUCCESS) {
				return result == null ? BaseVO.failure("云端上传没有返回结果") : result;
			}
			return server.putStringFile(text, path);
		};
	}

	/** 只覆盖本次生成的文件，保留站点已有附件。 */
	static void copyPages(Path pages, Path directory) throws IOException {
		if (!Files.isRegularFile(pages.resolve("index.html"))) {
			throw new IOException("整站输出缺少 index.html");
		}
		try (java.util.stream.Stream<Path> entries = Files.walk(pages)) {
			Iterator<Path> files = entries.filter(Files::isRegularFile).iterator();
			while (files.hasNext()) {
				Path source = files.next();
				String name = pages.relativize(source).toString().replace(File.separatorChar, '/');
				SitePageUtil.checkLocalPath(directory.toString() + "/", name);
				Path target = directory.resolve(name);
				Files.createDirectories(target.getParent());
				Files.copy(source, target, StandardCopyOption.REPLACE_EXISTING);
			}
		}
	}

	/** 同一后台内，域名变更和该站点的公网文件写入、清理共用锁。 */
	static Object siteLock(int siteId) {
		return SITE_LOCKS[Math.floorMod(siteId, SITE_LOCKS.length)];
	}

	static String publishLock(String target) {
		int separator = target.lastIndexOf('/');
		return target.substring(0, separator + 1) + "." + target.substring(separator + 1) + ".publish.lock";
	}


	/** 写出页面时沿用整站生成的路径规则，保留模板原本的 UTF-8 内容。 */
	static BaseVO writePage(Path pages, String text, String path) {
		String pathError = SitePageUtil.relativePathError(path);
		if (pathError != null) {
			return BaseVO.failure(pathError);
		}
		try {
			Path target = pages.resolve(path);
			Files.createDirectories(target.getParent());
			Files.write(target, text.getBytes(StandardCharsets.UTF_8));
			return BaseVO.success();
		} catch (IOException e) {
			return BaseVO.failure(e.getMessage());
		}
	}

	/** 使用 SEO 同款压缩工具，ZIP 根目录对应公网机站点目录。 */
	static Path createArchive(Path pages, Path workspace) throws Exception {
		if (!Files.isRegularFile(pages.resolve("index.html"))) {
			throw new IOException("整站输出缺少 index.html");
		}
		ZipUtil.zip(pages.toString() + File.separator, workspace.toString(), ARCHIVE_NAME);
		return workspace.resolve(ARCHIVE_NAME);
	}

	private static void deploy(Session session, String target, Path archive)
			throws IOException, JSchException, SftpException, InterruptedException {
		// 临时目录名由服务端生成，避免两次发布共用上传文件。
		String staging = WEB_ROOT + ".wangmarket-publish-" + UUID.randomUUID();
		String remoteArchive = staging + "/" + ARCHIVE_NAME;

		// 同一会话负责传包与执行部署，发布结束即释放。
		try {
			session.connect(CONNECT_TIMEOUT);
			run(session, "mkdir -m 700 -- " + staging, "创建远程发布目录");
			try {
				upload(session, archive, remoteArchive);
				// 沿用 SEO 的覆盖发布语义，保留站点目录中已上传的附件。
				run(session, "unzip -oq " + remoteArchive + " -d " + staging + "/pages"
						+ " && test -f " + staging + "/pages/index.html"
						// 创建站点时已建立编号目录，分离部署升级旧站也可能尚未建立。
						+ " && flock -w 60 " + publishLock(target) + " /bin/sh -c '"
						+ "if ! mkdir -p -- " + target + " || [ -L " + target + " ]; then "
						+ "echo \"站点目录无效，请检查目录权限\" >&2; exit 1; fi; "
						+ "cp -r -- " + staging + "/pages/. " + target + "/'",
						"解包并部署网站");
			} finally {
				try {
					run(session, "rm -rf -- " + staging, "清理远程发布目录");
				} catch (IOException | JSchException e) {
					LOGGER.log(Level.WARNING, "远程发布目录 " + staging + " 清理失败", e);
				}
			}
		} finally {
			session.disconnect();
		}
	}

	/** 整站发布、域名绑定和公网文件操作共用公网机配置。 */
	private static Session newSession() throws IOException, JSchException {
		return newSession(PublishUtil.getConfig());
	}

	/** 安装向导使用待验证的配置，连接成功前不修改在用的 SSH 参数。 */
	public static Session newSession(PublishConfig config) throws IOException, JSchException {
		if (config.host.isEmpty() || config.username.isEmpty() || config.password.isEmpty()) {
			throw new IOException("请在 application.properties 中填写 cloud.server.sftp.host、"
					+ "cloud.server.sftp.username 和 cloud.server.sftp.password");
		}
		Session session = new JSch().getSession(config.username, config.host, config.getPort());
		session.setPassword(config.password);
		session.setConfig("PreferredAuthentications", "password");
		// 与现有 SEO 部署兼容，连接使用部署方填写的地址和账号密码。
		session.setConfig("StrictHostKeyChecking", "no");
		session.setServerAliveInterval(CONNECT_TIMEOUT);
		return session;
	}

	/** 供域名绑定执行一次远程配置，操作完成后释放 SSH 会话。 */
	static String runRemoteCommand(String command, String step, byte[] input) throws IOException, JSchException, InterruptedException {
		Session session = newSession();
		try {
			session.connect(CONNECT_TIMEOUT);
			return run(session, command, step, input);
		} finally {
			session.disconnect();
		}
	}

	/** 用于整站发布成功后，沿用 TemplateCMS 的文件写入接口补传插件文件。 */
	static GenerateHtmlInterface publishedFileWriter(String target, RemoteFileUpload upload) {
		return (text, path) -> {
			String pathError = SitePageUtil.relativePathError(path);
			if (pathError != null) {
				return BaseVO.failure(pathError);
			}
			String remotePath = target + "/" + path;
			byte[] content = text.getBytes(StandardCharsets.UTF_8);
			Exception lastFailure;
			int attempts = 0;
			do {
				attempts++;
				try {
					// 每次从头覆盖，首次上传成功或重试成功后立即返回。
					upload.put(content, remotePath);
					return BaseVO.success();
				} catch (IOException | JSchException | SftpException e) {
					lastFailure = e;
				}
			} while (attempts < FILE_UPLOAD_ATTEMPTS);
			LOGGER.log(Level.WARNING, "插件文件补传失败：" + remotePath, lastFailure);
			return BaseVO.failure("补传 " + path + " 尝试 " + FILE_UPLOAD_ATTEMPTS
					+ " 次后失败：" + lastFailure.getMessage());
		};
	}

	@FunctionalInterface
	interface RemoteFileUpload {
		void put(byte[] content, String remotePath) throws IOException, JSchException, SftpException;
	}

	/** 删除当前发布目录中的单个 HTML 页面。文件已不存在时视为清理完成。 */
	public static BaseVO deletePublishedPage(Site site, String filename) {
		return deletePublishedPage(site, filename, path -> withPublishedSftp(channel -> channel.rm(path)));
	}

	/** 按栏目复用同一通道。单个页面失败交给调用方处理，其余文件继续使用原连接。 */
	public static void withPageDelete(java.util.function.Consumer<RemoteFileDelete> operation)
			throws IOException, JSchException, SftpException {
		withPublishedSftp(channel -> operation.accept(channel::rm));
	}

	public static BaseVO deletePublishedPage(Site site, String filename, RemoteFileDelete delete) {
		String pathError = SitePageUtil.relativePathError(filename, "文章 HTML 文件名");
		if (pathError != null) {
			return BaseVO.failure(pathError);
		}
		if (filename.indexOf('/') >= 0 || !filename.endsWith(".html")) {
			return BaseVO.failure("公网页面清理只接受单个 .html 文件名");
		}
		try {
			delete.remove(deploymentDirectory(site) + "/" + filename);
			return BaseVO.success();
		} catch (IOException | JSchException | SftpException e) {
			// 补删或重复清理同一页面时，服务端可能返回文件不存在。
			if (e instanceof SftpException && ((SftpException) e).id == ChannelSftp.SSH_FX_NO_SUCH_FILE) {
				return BaseVO.success();
			}
			String reason = e.getMessage();
			return BaseVO.failure("删除 " + filename + " 失败："
					+ (reason == null || reason.isEmpty() ? e.getClass().getSimpleName() : reason));
		}
	}

	@FunctionalInterface
	public interface RemoteFileDelete {
		void remove(String path) throws IOException, JSchException, SftpException;
	}

	/**
	 * 统一处理 AttachmentUtil 的站点图片上传结果，失败时由调用方按原有接口格式提示。
	 * 表单使用 upload.url，旧版栏目和轮播等字段使用返回值（原文件名或已同步的公网地址）。
	 * 保留原文件名和本地路径，避免影响日志和上传组件的其他调用方。
	 */
	public static String syncUploadedImage(int siteId, UploadFileVO upload) {
		if (upload.getResult() != UploadFileVO.SUCCESS) {
			return null;
		}
		try {
			String publicUrl = syncUploadedAttachment(siteId, upload.getPath(), null, AttachmentType.IMAGE);
			if (publicUrl == null) {
				return upload.getFileName();
			}
			upload.setUrl(publicUrl);
			return publicUrl;
		} catch (IOException e) {
			upload.setBaseVO(UploadFileVO.FAILURE, e.getMessage());
			upload.setUrl(null);
			return null;
		}
	}

	/** 保留原有文章图片接口，供已有调用方使用。 */
	public static String syncUploadedNewsImage(int siteId, String storagePath, String originalUrl) throws IOException {
		return syncUploadedNewsImage(siteId, storagePath, originalUrl, null);
	}

	/** UEditor 使用自己的本地上传根目录；传入 null 时沿用附件存储组件的根目录。 */
	public static String syncUploadedNewsImage(int siteId, String storagePath, String originalUrl, String localRoot)
			throws IOException {
		return syncUploadedNewsAttachment(siteId, storagePath, originalUrl, localRoot, AttachmentType.IMAGE);
	}

	/** 普通附件和视频只允许同步编辑器对应的保存目录，其他图片入口始终校验图片内容。 */
	public enum AttachmentType {
		IMAGE, FILE, VIDEO;

		boolean acceptsPath(String path) {
			if (this == FILE) {
				return path.startsWith("news/file/");
			}
			if (this == VIDEO) {
				return path.startsWith("news/video/");
			}
			// images 下只有二维码使用固定文件名。
			return path.startsWith("news/") || path.startsWith("templateimage/") || path.startsWith("carousel/")
					|| path.startsWith("column_icon/") || path.equals("images/qr.jpg");
		}
	}

	/** 编辑器已按对应动作校验文件后缀和大小。仅 SEO 本地上传成功同步后替换访问地址。 */
	public static String syncUploadedNewsAttachment(int siteId, String storagePath, String originalUrl,
			String localRoot, AttachmentType type) throws IOException {
		String url = syncUploadedAttachment(siteId, storagePath, localRoot, type);
		return url == null ? originalUrl : url;
	}

	/** 以数据库中的当前发布方式及域名为准。无需同步时返回 null，由调用方沿用原存储结果。 */
	private static String syncUploadedAttachment(int siteId, String storagePath, String localRoot, AttachmentType type)
			throws IOException {
		if (siteId <= 0 || PublishUtil.getPublishType(null) != PublishUtil.TYPE_SEO) {
			return null;
		}
		StorageInterface storage = AttachmentUtil.getStorageMode();
		if (!(storage instanceof LocalStorage)) {
			return null;
		}
		synchronized (siteLock(siteId)) {
			Site site;
			try {
				site = SpringUtil.getSqlService().findById(Site.class, siteId);
			} catch (RuntimeException e) {
				throw new IOException("读取站点发布配置失败", e);
			}
			if (site == null) {
				throw new IOException("站点不存在，无法同步公网附件");
			}
			if (PublishUtil.getPublishType(site) != PublishUtil.TYPE_SEO) {
				return null;
			}
			String sourceRoot = localRoot == null ? ((LocalStorage) storage).getLocalFilePath() : localRoot;
			return syncUploadedAttachment(site, sourceRoot, storagePath, type, SeparatedSitePublisher::uploadAttachment);
		}
	}

	static String syncUploadedAttachment(Site site, String localRoot, String storagePath, AttachmentType type,
			AttachmentUpload upload) throws IOException {
		String url = DomainUtil.publicUrl(site);
		if (url.isEmpty()) {
			throw new IOException("请先绑定域名，再上传图片或附件");
		}
		String sitePrefix = "site/" + site.getId() + "/";
		if (storagePath == null || !storagePath.startsWith(sitePrefix)) {
			throw new IOException("上传结果不在当前站点目录内");
		}
		String path = storagePath.substring(sitePrefix.length());
		if (!type.acceptsPath(path)) {
			throw new IOException("上传结果不在当前站点对应的附件目录内");
		}
		SitePageUtil.checkLocalPath(localRoot, storagePath);
		// 与 LocalStorage 写入和 checkLocalPath 校验使用相同的路径，兼容 Windows Tomcat 返回的 /C:/ 根目录。
		Path source = new File(localRoot + storagePath).toPath();
		if (!Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS)) {
			throw new IOException("本地上传结果不是可读取的普通文件");
		}
		// 普通附件选择器也允许上传图片，沿用图片入口的格式校验。
		checkImage(source, type == AttachmentType.IMAGE);
		String relativePath = "fileupload/" + path;
		try {
			upload.put(source, deploymentDirectory(site), relativePath);
		} catch (IOException | JSchException | SftpException e) {
			LOGGER.log(Level.WARNING, "站点 " + site.getId() + " 公网附件同步失败：" + relativePath, e);
			String reason = e.getMessage();
			throw new IOException("公网附件上传失败：" + (reason == null ? e.getClass().getSimpleName() : reason), e);
		}
		// 目前分离发布按 HTTP 提供访问，路径编码用于兼容合法的非 ASCII 文件名。
		return UriComponentsBuilder.fromHttpUrl(url).path(relativePath).build().encode().toUriString();
	}

	/** 公网同步只接收和编辑器一致的图片类型，并用文件内容检查实际格式。 */
	private static void checkImage(Path source, boolean imageRequired) throws IOException {
		String name = source.getFileName().toString();
		String error = "公网图片只支持内容与后缀一致的 PNG、JPEG、GIF 和 BMP 文件";
		int extension = name.lastIndexOf('.');
		if (extension <= 0 || !name.substring(extension + 1).matches("(?i)png|jpe?g|gif|bmp")) {
			if (imageRequired) {
				throw new IOException(error);
			}
			return;
		}
		String suffix = name.substring(extension + 1);
		try (ImageInputStream input = ImageIO.createImageInputStream(source.toFile())) {
			Iterator<ImageReader> readers = ImageIO.getImageReaders(input);
			if (!readers.hasNext()) {
				throw new IOException(error);
			}
			ImageReader reader = readers.next();
			try {
				String format = "jpg".equalsIgnoreCase(suffix) ? "jpeg" : suffix;
				if (!format.equalsIgnoreCase(reader.getFormatName())) {
					throw new IOException(error);
				}
				// 读取尺寸，验证图片头信息而无需将整张图解码到内存。
				reader.setInput(input);
				if (reader.getWidth(0) <= 0 || reader.getHeight(0) <= 0) {
					throw new IOException(error);
				}
			} finally {
				reader.dispose();
			}
		}
	}

	@FunctionalInterface
	interface AttachmentUpload {
		void put(Path source, String siteRoot, String relativePath) throws IOException, JSchException, SftpException;
	}

	/** 仅清理一个远程附件。逐级检查父目录，拒绝穿过符号链接，文件已缺失视作完成。 */
	static void deleteAttachment(String siteRoot, String relativePath)
			throws IOException, JSchException, SftpException {
		withPublishedSftp(channel -> {
			try {
				String parent = siteRoot;
				for (String part : relativePath.split("/")) {
					if (!channel.lstat(parent).isDir()) {
						throw new IOException("附件父目录无效");
					}
					parent += "/" + part;
				}
				SftpATTRS file = channel.lstat(parent);
				if (!file.isReg()) {
					throw new IOException("仅允许删除普通附件文件");
				}
				channel.rm(parent);
			} catch (SftpException e) {
				if (e.id != ChannelSftp.SSH_FX_NO_SUCH_FILE) {
					throw e;
				}
			}
		});
	}

	static void uploadAttachment(Path source, String siteRoot, String relativePath)
			throws IOException, JSchException, SftpException {
		withPublishedSftp(channel -> {
			// 站点根目录由公网机配置提供。首次上传只创建其下的附件子目录。
			String directory = siteRoot;
			if (!channel.lstat(directory).isDir()) {
				throw new IOException("公网机上的站点目录无效");
			}
			for (String segment : relativePath.substring(0, relativePath.lastIndexOf('/')).split("/")) {
				directory += "/" + segment;
				try {
					channel.mkdir(directory);
				} catch (SftpException e) {
					// 目录可能已存在或刚由另一上传请求创建。检查路径为实际目录后继续。
					SftpATTRS attributes;
					try {
						attributes = channel.lstat(directory);
					} catch (SftpException statError) {
						e.addSuppressed(statError);
						throw e;
					}
					if (!attributes.isDir()) {
						throw new IOException("公网附件路径存在非目录项", e);
					}
				}
			}
			// 分段写入期间使用独立文件名。大小校验通过后才启用最终的访问路径。
			String temporary = directory + "/.upload-" + UUID.randomUUID();
			try {
				long size = Files.size(source);
				try (InputStream input = Files.newInputStream(source)) {
					channel.put(input, temporary);
				}
				if (channel.stat(temporary).getSize() != size) {
					throw new IOException("公网附件大小与本地不符");
				}
				channel.rename(temporary, siteRoot + "/" + relativePath);
			} catch (IOException | SftpException e) {
				try {
					channel.rm(temporary);
				} catch (SftpException cleanup) {
					if (cleanup.id != ChannelSftp.SSH_FX_NO_SUCH_FILE) {
						e.addSuppressed(cleanup);
					}
				}
				throw e;
			}
		});
	}

	private static void uploadPublishedFile(byte[] content, String remotePath)
			throws IOException, JSchException, SftpException {
		// 每次尝试使用新连接和新输入流，网络中断后可以重新传完整文件。
		withPublishedSftp(channel -> {
			channel.put(new ByteArrayInputStream(content), remotePath, ChannelSftp.OVERWRITE);
			if (channel.stat(remotePath).getSize() != content.length) {
				throw new IOException("公网机上的插件文件大小与本地不符");
			}
		});
	}

	@FunctionalInterface
	private interface SftpOperation {
		void run(ChannelSftp channel) throws IOException, SftpException;
	}

	/** 公网文件操作结束后释放 SFTP 通道和 SSH 会话。 */
	private static void withPublishedSftp(SftpOperation operation) throws IOException, JSchException, SftpException {
		Session session = newSession();
		try {
			session.connect(CONNECT_TIMEOUT);
			ChannelSftp channel = (ChannelSftp) session.openChannel("sftp");
			try {
				channel.connect(CONNECT_TIMEOUT);
				operation.run(channel);
			} finally {
				channel.disconnect();
			}
		} finally {
			session.disconnect();
		}
	}

	private static void upload(Session session, Path archive, String remoteArchive)
			throws JSchException, SftpException, IOException {
		ChannelSftp channel = (ChannelSftp) session.openChannel("sftp");
		try {
			channel.connect(CONNECT_TIMEOUT);
			channel.put(archive.toString(), remoteArchive);
			if (channel.stat(remoteArchive).getSize() != Files.size(archive)) {
				throw new IOException("公网机上的 ZIP 文件大小与本地不符");
			}
		} finally {
			channel.disconnect();
		}
	}

	/** SSH 命令只有退出状态为 0 才算成功，包括解包和复制中的任一步失败。 */
	private static void run(Session session, String command, String step)
			throws JSchException, IOException, InterruptedException {
		run(session, command, step, null);
	}

	/** 提供给同一 SSH 会话内的发布操作和模板库插件，统一处理超时和错误信息。 */
	public static String run(Session session, String command, String step, byte[] input)
			throws JSchException, IOException, InterruptedException {
		// 安装和发布命令只需要简短状态，继续使用原有输出上限。
		ByteArrayOutputStream output = commandOutput();
		run(session, command, step, input, output);
		return output.toString("UTF-8").trim();
	}

	/** 大批量站点统计直接写入调用方提供的文件流，避免把 JSON 截断成 4 KiB 或堆积在堆内存里。 */
	public static void run(Session session, String command, String step, byte[] input, OutputStream output)
			throws JSchException, IOException, InterruptedException {
		ChannelExec channel = (ChannelExec) session.openChannel("exec");
		try {
			ByteArrayOutputStream error = commandOutput();
			channel.setOutputStream(output, true);
			channel.setErrStream(error);
			channel.setCommand(command);
			if (input != null) {
				channel.setInputStream(new ByteArrayInputStream(input));
			}
			channel.connect(CONNECT_TIMEOUT);
			long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(COMMAND_TIMEOUT);
			while (!channel.isClosed()) {
				if (System.nanoTime() >= deadline) {
					throw new IOException(step + "超时");
				}
				Thread.sleep(50);
			}
			if (channel.getExitStatus() != 0) {
				String detail = new String(error.toByteArray(), StandardCharsets.UTF_8).trim();
				throw new IOException(step + "失败，SSH 退出状态 " + channel.getExitStatus()
						+ (detail.isEmpty() ? "" : "：" + detail));
			}
		} finally {
			channel.disconnect();
		}
	}

	private static ByteArrayOutputStream commandOutput() {
		return new ByteArrayOutputStream() {
			@Override
			public synchronized void write(byte[] bytes, int offset, int length) {
				super.write(bytes, offset, Math.min(length, 4_096 - count));
			}
		};
	}

	private static GenerateSiteVO failure(String message) {
		GenerateSiteVO result = new GenerateSiteVO();
		result.setBaseVO(BaseVO.FAILURE, message);
		return result;
	}
}
