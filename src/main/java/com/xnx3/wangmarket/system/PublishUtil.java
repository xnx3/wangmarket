package com.xnx3.wangmarket.system;

import org.springframework.stereotype.Component;

import com.xnx3.j2ee.util.ApplicationPropertiesUtil;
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

	private static final String PROPERTY = "wangmarket.deployment.mode";

	// 安装配置只决定默认站点的发布方式。每个站点的自定义配置在发布时读取。
	private static final int DEFAULT_PUBLISH_TYPE =
			parseDefaultPublishType(ApplicationPropertiesUtil.getProperty(PROPERTY));

	/**
	 * 站点显式选择的发布目标优先，其余站点由全局配置决定使用 Wangmarket 还是 SEO。
	 * @param site 本次整站发布的站点
	 * @return {@link #TYPE_WANGMARKET}、{@link #TYPE_SEO} 或 {@link #TYPE_CUSTOM}
	 */
	public static int getPublishType(Site site) {
		return getPublishType(site, DEFAULT_PUBLISH_TYPE);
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
		String domain = DomainUtil.normalizeBindDomain(site.getBindDomain());
		if (domain == null || domain.isEmpty()) {
			return "SEO 分离发布请先绑定有效域名，再" + operation;
		}
		return null;
	}

	/** 站点附件落盘前按数据库中的实际发布方式和域名校验，兼容其他会话刚完成绑定的情况。 */
	public static String getAttachmentUploadError(Site site) {
		if (site == null || site.getId() == null || DEFAULT_PUBLISH_TYPE != TYPE_SEO) {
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
		throw new IllegalArgumentException(PROPERTY + " 只能设置为 combined 或 separated");
	}
}
