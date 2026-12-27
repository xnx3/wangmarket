package com.xnx3.wangmarket.domain.controller;

import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.RequestMapping;

/** 网站页面由 site-request 直接提供。后台域名和 IP 的首页共用现有安装、登录及控制台入口。 */
@Controller
public class PublicController {
	@RequestMapping({"/", "/index.html"})
	public String index() {
		// 站内转发保留访客访问时的主机名及端口，避免将 Tomcat 内部地址写进跳转链接。
		return "forward:/login.do";
	}
}
