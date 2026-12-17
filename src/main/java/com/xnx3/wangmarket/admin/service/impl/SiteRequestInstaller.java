package com.xnx3.wangmarket.admin.service.impl;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.Logger;

import org.apache.commons.codec.digest.DigestUtils;
import org.springframework.core.io.ClassPathResource;
import org.springframework.util.StreamUtils;

import com.jcraft.jsch.ChannelSftp;
import com.jcraft.jsch.JSchException;
import com.jcraft.jsch.Session;
import com.jcraft.jsch.SftpException;
import com.xnx3.wangmarket.admin.G;
import com.xnx3.wangmarket.system.PublishConfig;
import com.xnx3.wangmarket.system.PublishUtil;

/** 首次安装时检查公网机并部署访问服务。连接测试、下载失败都不会改变当前发布配置。 */
public final class SiteRequestInstaller {
	private static final Logger LOGGER = Logger.getLogger(SiteRequestInstaller.class.getName());
	private static final String DOWNLOAD = "https://down.zvo.cn/wangmarket/site-request";
	// 与 Linux x86_64 静态发行版一同更新，下载地址和摘要均不接受浏览器传参。
	private static final int SIZE = 2_564_144;
	private static final String SHA256 = "fd826ac2a338334ab7b87a31ed2cc6bf424c43d8e2498053b0c986a6a808d0e5";

	private SiteRequestInstaller() {
	}

	/** 测试与实际安装分别校验当前服务器，不能依赖浏览器上一次的测试结果。 */
	public static String prepare(PublishConfig config, boolean testOnly)
			throws IOException, JSchException, SftpException, InterruptedException {
		if (config.type != PublishUtil.TYPE_SEO || !config.host.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}")
				|| config.username.isEmpty() || config.password.isEmpty()) {
			throw new IOException("请填写服务器 IPv4 地址、SSH 账号和密码");
		}
		for (String part : config.host.split("\\.")) {
			if (Integer.parseInt(part) > 255) {
				throw new IOException("请填写有效的服务器 IPv4 地址");
			}
		}

		Session session = SeparatedSitePublisher.newSession(config);
		try {
			session.connect(SeparatedSitePublisher.CONNECT_TIMEOUT);
			ChannelSftp sftp = (ChannelSftp) session.openChannel("sftp");
			try {
				sftp.connect(SeparatedSitePublisher.CONNECT_TIMEOUT);
				byte[] script = resource("install.sh");
				String status = SeparatedSitePublisher.run(session, "/bin/sh -s -- check", "检查公网服务器", script);
				if ("existing".equals(status)) {
					return "已有访问服务运行正常，可直接使用";
				}
				if (!"fresh".equals(status)) {
					throw new IOException("无法确认公网服务器的安装状态");
				}
				if (testOnly) {
					return "连接成功，服务器环境检查通过";
				}
				install(session, sftp, script);
				return "访问服务已安装并启动";
			} finally {
				sftp.disconnect();
			}
		} finally {
			session.disconnect();
		}
	}

	/** 使用后台生成的临时目录。远程命令只包含固定参数、摘要和随机目录名。 */
	private static void install(Session session, ChannelSftp sftp, byte[] script)
			throws IOException, SftpException, JSchException, InterruptedException {
		byte[] binary;
		try {
			binary = download();
		} catch (IOException e) {
			throw new IOException("从 down.zvo.cn 下载访问程序失败，请检查管理端网络及文件版本。" + e.getMessage(), e);
		}
		String dir = "/tmp/wangmarket-" + UUID.randomUUID();
		String target = dir + "/site-request";
		sftp.mkdir(dir);
		try {
			sftp.chmod(0700, dir);
			sftp.put(new ByteArrayInputStream(binary), target);
			sftp.put(new ByteArrayInputStream(resource("site-request.service")), target + ".service");
			String status = SeparatedSitePublisher.run(session, "/bin/sh -s -- install " + target + " " + SHA256,
					"安装公网访问服务", script);
			if (!"installed".equals(status) && !"existing".equals(status)) {
				throw new IOException("未收到访问服务启动成功的确认，请重新测试连接");
			}
		} finally {
			try {
				SeparatedSitePublisher.run(session, "rm -f -- " + target + " " + target + ".service && rmdir -- " + dir,
						"清理安装文件", null);
			} catch (IOException | JSchException e) {
				LOGGER.log(Level.WARNING, "无法清理本次安装的临时目录 " + dir, e);
			}
		}
	}

	// Windows 检出的资源可能使用 CRLF，交给 Linux 的 shell 和 systemd 前统一行尾。
	static byte[] resource(String name) throws IOException {
		try (InputStream input = new ClassPathResource("META-INF/site-request/" + name).getInputStream()) {
			return StreamUtils.copyToString(input, StandardCharsets.UTF_8).replace("\r\n", "\n").getBytes(StandardCharsets.UTF_8);
		}
	}

	private static byte[] download() throws IOException {
		HttpURLConnection connection = (HttpURLConnection) new URL(DOWNLOAD).openConnection();
		// 下载站会拒绝 Java 默认客户端标识，明确标注网市场安装程序及版本。
		connection.setRequestProperty("User-Agent", "Wangmarket-Installer/" + G.VERSION);
		connection.setConnectTimeout(15_000);
		connection.setReadTimeout(30_000);
		connection.setInstanceFollowRedirects(false);
		try {
			if (connection.getResponseCode() != HttpURLConnection.HTTP_OK) {
				throw new IOException("HTTP " + connection.getResponseCode());
			}
			try (InputStream input = connection.getInputStream()) {
				return verifiedBinary(input);
			}
		} finally {
			connection.disconnect();
		}
	}

	/** 固定读取上限，拒绝截断、超长及相同大小但内容错误的文件。 */
	static byte[] verifiedBinary(InputStream input) throws IOException {
		byte[] data = new byte[SIZE];
		try {
			new DataInputStream(input).readFully(data);
		} catch (EOFException e) {
			throw new IOException("下载的访问程序不完整，请重新安装", e);
		}
		if (input.read() != -1 || !SHA256.equals(DigestUtils.sha256Hex(data))) {
			throw new IOException("访问程序校验失败，请检查下载文件的版本和完整性");
		}
		return data;
	}
}
