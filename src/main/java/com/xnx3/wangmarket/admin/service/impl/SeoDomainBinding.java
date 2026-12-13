package com.xnx3.wangmarket.admin.service.impl;

import java.io.IOException;
import java.util.logging.Level;
import java.util.logging.Logger;

import org.springframework.web.util.HtmlUtils;

import com.jcraft.jsch.JSchException;
import com.xnx3.j2ee.vo.BaseVO;
import com.xnx3.wangmarket.admin.util.DomainUtil;

/** SEO 发布机的域名初始化，沿用原项目的站点目录与 Nginx 安装位置。 */
final class SeoDomainBinding {

	private static final Logger LOGGER = Logger.getLogger(SeoDomainBinding.class.getName());
	private static final String VHOSTS = "/mnt/nginx/conf/vhosts/";
	private static final String NGINX = "/mnt/nginx/sbin/nginx";

	private SeoDomainBinding() { }

	static BaseVO bind(String domain) {
		return bind(domain, SeparatedSitePublisher::runRemoteCommand);
	}

	static BaseVO bind(String domain, RemoteCommand remote) {
		String normalized = DomainUtil.normalizeBindDomain(domain);
		if (normalized == null || normalized.isEmpty()) {
			return BaseVO.failure("请填写有效的绑定域名");
		}
		try {
			remote.run(configureCommand(normalized), "配置 SEO 发布机域名 " + normalized);
			return BaseVO.success();
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return BaseVO.failure("配置 SEO 发布机域名已中断，请重新提交");
		} catch (IOException | JSchException e) {
			LOGGER.log(Level.WARNING, "配置 SEO 发布机域名失败：" + normalized, e);
			return BaseVO.failure("配置 SEO 发布机域名失败：" + HtmlUtils.htmlEscape(String.valueOf(e.getMessage())));
		}
	}

	private static String configureCommand(String domain) {
		String root = SeparatedSitePublisher.WEB_ROOT + domain;
		String config = VHOSTS + domain + ".conf";
		// 域名已通过 DomainUtil 校验，可以安全地放入固定脚本与 Nginx 配置。
		// 同一把锁串行执行配置检测与重载，暂存文件不匹配 vhosts/*.conf。
		// 只允许重试内容相同的配置，保留发布机上手工维护的同名配置。
		return "flock -w 30 " + VHOSTS + ".wangmarket-bind.lock /bin/sh -s <<'WANGMARKET_BIND'\n"
				+ "set -eu\n"
				+ "root=" + root + "\n"
				+ "config=" + config + "\n"
				+ "if [ -L \"$root\" ] || [ -L \"$config\" ]; then echo '站点目录或配置是符号链接' >&2; exit 1; fi\n"
				+ "mkdir -p -- \"$root\"\n"
				+ "tmp=$(mktemp \"${config}.tmp.XXXXXX\")\n"
				+ "created=0\n"
				+ "cleanup() { status=$?; rm -f -- \"$tmp\"; "
				+ "if [ \"$status\" -ne 0 ] && [ \"$created\" -eq 1 ]; then rm -f -- \"$config\"; fi; }\n"
				+ "trap cleanup EXIT\n"
				+ "trap 'exit 1' HUP INT TERM\n"
				+ "cat >\"$tmp\" <<'WANGMARKET_NGINX'\n"
				+ "server {\n"
				+ "    listen 80;\n"
				+ "    server_name " + domain + ";\n"
				+ "    root " + root + "/;\n"
				+ "    index index.html;\n"
				+ "}\n"
				+ "WANGMARKET_NGINX\n"
				+ "if [ -e \"$config\" ]; then\n"
				+ "    if [ ! -f \"$config\" ] || ! cmp -s \"$tmp\" \"$config\"; then "
				+ "echo '发布机已有不同的同名 Nginx 配置，请管理员检查' >&2; exit 1; fi\n"
				+ "else\n"
				+ "    ln -T -- \"$tmp\" \"$config\"\n"
				+ "    created=1\n"
				+ "fi\n"
				+ "check=$(" + NGINX + " -t 2>&1) || { printf '%s\\n' \"$check\" >&2; exit 1; }\n"
				+ "if printf '%s\\n' \"$check\" | grep -Fq 'conflicting server name \"" + domain + "\"'; then "
				+ "printf '%s\\n' \"$check\" >&2; exit 1; fi\n"
				+ NGINX + " -s reload\n"
				+ "WANGMARKET_BIND\n";
	}

	@FunctionalInterface
	interface RemoteCommand {
		void run(String command, String step) throws IOException, JSchException, InterruptedException;
	}
}
