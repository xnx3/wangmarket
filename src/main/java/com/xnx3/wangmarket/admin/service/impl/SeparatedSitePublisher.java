package com.xnx3.wangmarket.admin.service.impl;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.logging.Level;
import java.util.logging.Logger;

import com.jcraft.jsch.ChannelExec;
import com.jcraft.jsch.ChannelSftp;
import com.jcraft.jsch.JSch;
import com.jcraft.jsch.JSchException;
import com.jcraft.jsch.Session;
import com.jcraft.jsch.SftpException;
import com.xnx3.FileUtil;
import com.xnx3.ZipUtil;
import com.xnx3.j2ee.util.ApplicationPropertiesUtil;
import com.xnx3.j2ee.vo.BaseVO;
import com.xnx3.wangmarket.admin.cache.generateSite.GenerateHtmlInterface;
import com.xnx3.wangmarket.admin.entity.Site;
import com.xnx3.wangmarket.admin.util.DomainUtil;
import com.xnx3.wangmarket.admin.util.SitePageUtil;
import com.xnx3.wangmarket.admin.vo.GenerateSiteVO;

/**
 * 分离部署下的整站发布。沿用 SEO 的 SSH 登录配置和公网目录布局，
 * 将本次生成的页面打包，经 SFTP 上传，最后通过 SSH 解包到站点目录。
 */
final class SeparatedSitePublisher {
	private static final Logger LOGGER = Logger.getLogger(SeparatedSitePublisher.class.getName());
	private static final String WEB_ROOT = "/mnt/web/";
	private static final String ARCHIVE_NAME = "html.zip";
	private static final int CONNECT_TIMEOUT = 15_000;
	private static final int COMMAND_TIMEOUT = 120_000;

	private SeparatedSitePublisher() {
	}

	/**
	 * 先完成整站生成，再连接公网机。生成或部署失败时沿用后台原有的失败响应。
	 */
	static GenerateSiteVO publish(Site site, Function<GenerateHtmlInterface, GenerateSiteVO> generate) {
		String domain = DomainUtil.normalizeBindDomain(site.getBindDomain());
		if (domain == null || domain.isEmpty()) {
			return failure("分离部署发布网站前，请先绑定有效域名");
		}
		String host = ApplicationPropertiesUtil.getProperty("cloud.server.sftp.host");
		String username = ApplicationPropertiesUtil.getProperty("cloud.server.sftp.username");
		String password = ApplicationPropertiesUtil.getProperty("cloud.server.sftp.password");
		if (host == null || host.trim().isEmpty() || username == null || username.trim().isEmpty()
				|| password == null || password.isEmpty()) {
			return failure("分离部署发布失败，请在 application.properties 中填写 cloud.server.sftp.host、"
					+ "cloud.server.sftp.username 和 cloud.server.sftp.password");
		}

		Path workspace = null;
		try {
			// 每次生成使用独立目录，压缩包只包含本次生成的页面。
			workspace = Files.createTempDirectory("wangmarket-publish-");
			Path pages = Files.createDirectory(workspace.resolve("pages"));
			GenerateSiteVO result = generate.apply((text, path) -> writePage(pages, text, path));
			if (result.getResult() == BaseVO.FAILURE) {
				return result;
			}
			Path archive = createArchive(pages, workspace);
			deploy(host.trim(), username.trim(), password, domain, archive);
			return result;
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return failure("整站发布已中断");
		} catch (Exception e) {
			LOGGER.log(Level.SEVERE, "站点 " + site.getId() + " 整站发布失败", e);
			return failure("整站发布失败：" + e.getMessage());
		} finally {
			if (workspace != null) {
				FileUtil.deleteDirectory(workspace.toFile());
			}
		}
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

	private static void deploy(String host, String username, String password, String domain, Path archive)
			throws IOException, JSchException, SftpException, InterruptedException {
		// 域名已由 DomainUtil 校验。临时目录名由服务端生成，避免两次发布共用上传文件。
		String staging = WEB_ROOT + ".wangmarket-publish-" + UUID.randomUUID();
		String remoteArchive = staging + "/" + ARCHIVE_NAME;
		String live = WEB_ROOT + domain;

		// 复用 SEO 的账号密码登录方式。同一会话负责传包与执行部署，发布结束即释放。
		Session session = new JSch().getSession(username, host, 22);
		try {
			session.setPassword(password);
			session.setConfig("PreferredAuthentications", "password");
			// 与现有 SEO 部署兼容，连接使用部署方填写的地址和账号密码。
			session.setConfig("StrictHostKeyChecking", "no");
			session.setServerAliveInterval(CONNECT_TIMEOUT);
			session.connect(CONNECT_TIMEOUT);
			run(session, "mkdir -m 700 -- " + staging, "创建远程发布目录");
			try {
				upload(session, archive, remoteArchive);
				// 沿用 SEO 的覆盖发布语义，保留站点目录中已上传的附件。
				run(session, "unzip -oq " + remoteArchive + " -d " + staging + "/pages"
						+ " && test -f " + staging + "/pages/index.html"
						+ " && mkdir -p -- " + live
						+ " && flock -w 60 " + WEB_ROOT + "." + domain + ".publish.lock"
						+ " cp -r -- " + staging + "/pages/. " + live + "/",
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
		ChannelExec channel = (ChannelExec) session.openChannel("exec");
		try {
			channel.setCommand(command);
			channel.connect(CONNECT_TIMEOUT);
			long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(COMMAND_TIMEOUT);
			while (!channel.isClosed()) {
				if (System.nanoTime() >= deadline) {
					throw new IOException(step + "超时");
				}
				Thread.sleep(50);
			}
			if (channel.getExitStatus() != 0) {
				throw new IOException(step + "失败，SSH 退出状态 " + channel.getExitStatus());
			}
		} finally {
			channel.disconnect();
		}
	}

	private static GenerateSiteVO failure(String message) {
		GenerateSiteVO result = new GenerateSiteVO();
		result.setBaseVO(BaseVO.FAILURE, message);
		return result;
	}
}
