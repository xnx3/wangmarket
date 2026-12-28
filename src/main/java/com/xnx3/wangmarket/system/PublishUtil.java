package com.xnx3.wangmarket.system;

import org.springframework.stereotype.Component;

import cn.zvo.fileupload.storage.local.LocalStorage;

import com.xnx3.j2ee.util.ApplicationPropertiesUtil;
import com.xnx3.j2ee.util.AttachmentUtil;
import com.xnx3.j2ee.util.SpringUtil;
import com.xnx3.wangmarket.admin.entity.Site;
import com.xnx3.wangmarket.admin.util.DomainUtil;

/**
 * 根据站点设置和全局部署配置选择整站发布方式。
 * Spring 启动时加载本组件，并通过现有的 application.properties 读取逻辑校验全局配置。
 */
@Component
public final class PublishUtil {
	/** Wangmarket 原有的系统存储。 */
	public static final int TYPE_WANGMARKET = 1;
	/** SEO 分离部署的整站打包发布。 */
	public static final int TYPE_SEO = 2;
	/** 站点通过网站分离插件选择的自定义存储。 */
	public static final int TYPE_CUSTOM = 3;

	// 启动时读取一次。安装向导成功保存后整体切换，发布和附件上传无需重复读磁盘。
	private static volatile PublishConfig config = PublishConfig.load();

	// 与部署配置一起由 Java 启动时读取。缺省、留空以及其他值都不开启副本。
	private static final boolean KEEP_LOCAL_COPY = Boolean.parseBoolean(
			ApplicationPropertiesUtil.getProperty("fileupload.keep-local-copy"));

	/** 按实际存储组件判断，避免安装阶段的默认本地存储重复写入。模板插件共用此开关。 */
	public static boolean keepLocalCopy() {
		return KEEP_LOCAL_COPY && !(AttachmentUtil.getStorageMode() instanceof LocalStorage);
	}

	// 管理后台可能通过独立的内网端口访问，网站地址始终使用网站服务器配置的端口。
	private static volatile int websitePort = 80;

	public static int getWebsitePort() {
		return websitePort;
	}

	public static void setWebsitePort(int port) {
		if (port < 1 || port > 65535) {
			throw new IllegalArgumentException("网站访问端口无效");
		}
		websitePort = port;
	}

	public static PublishConfig getConfig() {
		return config;
	}

	static void activate(PublishConfig saved) {
		config = saved;
	}

	/**
	 * 站点显式选择的发布目标优先，其余站点由全局配置决定使用 Wangmarket 还是 SEO。
	 * @param site 本次整站发布的站点
	 * @return {@link #TYPE_WANGMARKET}、{@link #TYPE_SEO} 或 {@link #TYPE_CUSTOM}
	 */
	public static int getPublishType(Site site) {
		return getPublishType(site, config.type);
	}

	static int getPublishType(Site site, int defaultPublishType) {
		// Site 会将旧数据中的空值视为默认存储。网站分离插件也会为默认站点返回写入器，因此以站点配置为准。
		if (site != null && !Site.GENERATE_HTML_STORAGE_TYPE_DEFAULT.equals(site.getGenerateHtmlStorageType())) {
			return TYPE_CUSTOM;
		}
		return defaultPublishType;
	}

	/** 生成与上传共用域名要求，提示调用方在开始写文件前结束本次操作。 */
	public static String getDomainError(Site site, String operation) {
		if (DomainUtil.getDomain(site).isEmpty()) {
			return "请先绑定域名，再" + operation;
		}
		return null;
	}

	/** 站点附件落盘前按数据库中的实际发布方式和域名校验，兼容其他会话刚完成绑定的情况。 */
	public static String getAttachmentUploadError(Site site) {
		if (site == null || site.getId() == null || config.type != TYPE_SEO
				|| !(AttachmentUtil.getStorageMode() instanceof LocalStorage)) {
			return null;
		}
		Site currentSite = SpringUtil.getSqlService().findById(Site.class, site.getId());
		return currentSite == null ? "站点不存在，无法上传附件"
				: getAttachmentUploadError(currentSite, getPublishType(currentSite));
	}

	static String getAttachmentUploadError(Site site, int publishType) {
		return publishType == TYPE_SEO ? getDomainError(site, "上传图片或附件") : null;
	}


	/**
	 * 缺少配置时兼容旧安装。已填写的值必须是有效模式，避免误用同机部署。
	 */
	static int parseDefaultPublishType(String mode) {
		if (mode == null || "combined".equals(mode)) {
			return TYPE_WANGMARKET;
		}
		if ("separated".equals(mode)) {
			return TYPE_SEO;
		}
		throw new IllegalArgumentException(PublishConfig.MODE + " 只能设置为 combined 或 separated");
	}
}
