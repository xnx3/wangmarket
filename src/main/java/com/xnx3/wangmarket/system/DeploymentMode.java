package com.xnx3.wangmarket.system;

import org.springframework.stereotype.Component;

import com.xnx3.j2ee.util.ApplicationPropertiesUtil;

/**
 * 提供整套 WangMarket 安装共用的部署模式。
 * Spring 启动时加载本组件，复用现有的 application.properties 读取逻辑。
 */
@Component
public final class DeploymentMode {
	private static final String PROPERTY = "wangmarket.deployment.mode";

	// 类加载时完成校验并保存结果，确保其他组件即使先调用也能取得正确的模式。
	private static volatile boolean separated = parseMode(ApplicationPropertiesUtil.getProperty(PROPERTY));

	/**
	 * @return 网站访问与管理后台分离时返回 true，同机部署时返回 false
	 */
	public static boolean isSeparated() {
		return separated;
	}

	/**
	 * 缺少配置时兼容旧安装。已填写的值必须是有效模式，避免误用同机部署。
	 */
	static boolean parseMode(String mode) {
		if (mode == null || "combined".equals(mode)) {
			return false;
		}
		if ("separated".equals(mode)) {
			return true;
		}
		throw new IllegalArgumentException(PROPERTY + " 只能设置为 combined 或 separated");
	}
}
