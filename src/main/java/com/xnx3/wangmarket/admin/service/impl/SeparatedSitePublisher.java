package com.xnx3.wangmarket.admin.service.impl;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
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
	static final String WEB_ROOT = "/mnt/web/";
	// 兼容升级前已生成的页面，旧目录只用于首次绑定和文章清理。
	static final String LEGACY_DRAFT_ROOT = "/mnt/wangmarket-drafts/";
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
		String domainError = PublishUtil.getDomainError(site, "生成整站");
		if (domainError != null) {
			return failure(domainError);
		}
		Path workspace = null;
		try {
			String target = deploymentDirectory(site);
			// 生成前检查公网机配置，等页面打包完成后再建立 SSH 连接。
			Session session = newSession();
			// 每次生成使用独立目录，压缩包只包含本次生成的页面。
			workspace = Files.createTempDirectory("wangmarket-publish-");
			Path pages = Files.createDirectory(workspace.resolve("pages"));
			GenerateSiteVO result = generate.apply((text, path) -> writePage(pages, text, path));
			if (result.getResult() == BaseVO.FAILURE) {
				return result;
			}
			Path archive = createArchive(pages, workspace);
			int siteId = site.getId();
			synchronized (siteLock(siteId)) {
				// 页面生成期间可能换绑，提交发布前再次核对域名与发布方式。
				checkCurrentTarget(siteId, target);
				deploy(session, target, archive);
			}
			// 整站部署成功后，完成回调写出的站点地图等文件直接上传到本次发布的目录。
			result.getTemplate().setGenerateHtmlInterface(publishedFileWriter(target, (content, path) -> {
				synchronized (siteLock(siteId)) {
					checkCurrentTarget(siteId, target);
					uploadPublishedFile(content, path);
				}
			}));
			return result;
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return failure("整站发布已中断");
		} catch (Exception e) {
			LOGGER.log(Level.SEVERE, "站点 " + site.getId() + " 整站发布失败", e);
			return failure("整站发布失败：" + HtmlUtils.htmlEscape(String.valueOf(e.getMessage())));
		} finally {
			if (workspace != null) {
				FileUtil.deleteDirectory(workspace.toFile());
			}
		}
	}

	/** SEO 整站及单页操作只使用已绑定的域名目录。 */
	static String deploymentDirectory(Site site) throws IOException {
		String domainError = PublishUtil.getDomainError(site, "操作公网文件");
		if (domainError != null) {
			throw new IOException(domainError);
		}
		return WEB_ROOT + DomainUtil.normalizeBindDomain(site.getBindDomain());
	}

	private static void checkCurrentTarget(int siteId, String target) throws IOException {
		Site currentSite = SpringUtil.getSqlService().findById(Site.class, siteId);
		if (currentSite == null || PublishUtil.getPublishType(currentSite) != PublishUtil.TYPE_SEO
				|| !target.equals(deploymentDirectory(currentSite))) {
			throw new IOException("站点发布配置已变更，请重新生成整站");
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

	/** 旧版本曾允许纯数字域名，避免编号目录覆盖这种已上线的站点。 */
	static boolean isBoundNumericDomain(int siteId) {
		return SpringUtil.getSqlService().count("site", "WHERE TRIM(bind_domain) = '" + siteId + "'") > 0;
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
		// 域名已由 DomainUtil 校验。临时目录名由服务端生成，避免两次发布共用上传文件。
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
						// 站点目录由绑定流程创建。已被换绑改名的目录不可由旧发布任务重建。
						+ " && flock -w 60 " + publishLock(target) + " /bin/sh -c '"
						+ "if [ ! -d " + target + " ] || [ -L " + target + " ]; then "
						+ "echo \"站点目录无效或已更换域名，请检查绑定后重新生成整站\" >&2; exit 1; fi; "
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
	static Session newSession(PublishConfig config) throws IOException, JSchException {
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
	static void runRemoteCommand(String command, String step, byte[] input) throws IOException, JSchException, InterruptedException {
		Session session = newSession();
		try {
			session.connect(CONNECT_TIMEOUT);
			run(session, command, step, input);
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
		RemoteFileDelete delete = path -> withPublishedSftp(channel -> channel.rm(path));
		if (site.getId() == null || site.getId() <= 0) {
			return deletePublishedPage(site, filename, delete);
		}
		synchronized (siteLock(site.getId())) {
			// 删除期间若已完成绑定，按数据库中最新的域名清理改名后的目录。
			Site currentSite = SpringUtil.getSqlService().findById(Site.class, site.getId());
			if (currentSite == null || PublishUtil.getPublishType(currentSite) != PublishUtil.TYPE_SEO) {
				return BaseVO.failure("站点发布配置已变更，请重新清理页面");
			}
			if (!"".equals(DomainUtil.normalizeBindDomain(currentSite.getBindDomain()))) {
				return deletePublishedPage(currentSite, filename, delete);
			}
			if (isBoundNumericDomain(site.getId())) {
				return BaseVO.failure("站点编号与已有的绑定域名冲突，请管理员检查");
			}
			return deletePublishedPage(currentSite, filename, path -> withPublishedSftp(channel -> {
				try {
					channel.rm(path);
				} catch (SftpException e) {
					if (e.id != ChannelSftp.SSH_FX_NO_SUCH_FILE) {
						throw e;
					}
					// 只在新目录还未建立时访问旧结果。已有新整站时以新结果为准。
					if (!remoteDirectoryExists(channel, WEB_ROOT + site.getId())) {
						channel.rm(LEGACY_DRAFT_ROOT + site.getId() + "/" + filename);
					}
				}
			}));
		}
	}

	private static boolean remoteDirectoryExists(ChannelSftp channel, String path) throws SftpException {
		try {
			channel.lstat(path);
			return true;
		} catch (SftpException e) {
			if (e.id == ChannelSftp.SSH_FX_NO_SUCH_FILE) {
				return false;
			}
			throw e;
		}
	}

	static BaseVO deletePublishedPage(Site site, String filename, RemoteFileDelete delete) {
		String pathError = SitePageUtil.relativePathError(filename, "文章 HTML 文件名");
		if (pathError != null) {
			return BaseVO.failure(pathError);
		}
		if (filename.indexOf('/') >= 0 || !filename.endsWith(".html")) {
			return BaseVO.failure("公网页面清理只接受单个 .html 文件名");
		}
		try {
			// 旧版编号目录仍可能在首次绑定时上线，删除文章时需要清理它的旧页面。
			String target;
			if ("".equals(DomainUtil.normalizeBindDomain(site.getBindDomain()))) {
				if (site.getId() == null || site.getId() <= 0) {
					return BaseVO.success();
				}
				target = WEB_ROOT + site.getId();
			} else {
				target = deploymentDirectory(site);
			}
			delete.remove(target + "/" + filename);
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
	interface RemoteFileDelete {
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
		String domain = DomainUtil.normalizeBindDomain(site.getBindDomain());
		if (domain == null || domain.isEmpty()) {
			throw new IOException("上传公网附件前，请先为站点绑定有效域名");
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
			upload.put(source, WEB_ROOT + domain, relativePath);
		} catch (IOException | JSchException | SftpException e) {
			LOGGER.log(Level.WARNING, "站点 " + site.getId() + " 公网附件同步失败：" + relativePath, e);
			String reason = e.getMessage();
			throw new IOException("公网附件上传失败：" + (reason == null ? e.getClass().getSimpleName() : reason), e);
		}
		// 目前分离发布按 HTTP 提供访问，路径编码用于兼容合法的非 ASCII 文件名。
		return UriComponentsBuilder.fromHttpUrl("http://" + domain).path("/" + relativePath).build().encode().toUriString();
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

	private static void uploadAttachment(Path source, String siteRoot, String relativePath)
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

	static String run(Session session, String command, String step, byte[] input)
			throws JSchException, IOException, InterruptedException {
		ChannelExec channel = (ChannelExec) session.openChannel("exec");
		try {
			// 安装检查通过标准输出返回服务状态。两种输出均限制大小，防止远程命令大量输出。
			ByteArrayOutputStream output = commandOutput();
			ByteArrayOutputStream error = commandOutput();
			channel.setOutputStream(output);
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
			return output.toString("UTF-8").trim();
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
