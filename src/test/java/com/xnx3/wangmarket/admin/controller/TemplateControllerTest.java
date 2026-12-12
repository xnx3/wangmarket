package com.xnx3.wangmarket.admin.controller;

import static org.junit.Assert.assertEquals;

import java.lang.reflect.InvocationTargetException;

import org.junit.Test;
import org.springframework.web.util.HtmlUtils;

public class TemplateControllerTest {
	@Test
	public void reportsTheOriginalPluginFailureAfterPublishing() {
		String reason = "页面“sitemap.xml”写出失败：补传 sitemap.xml 尝试 3 次后失败：连接中断";
		InvocationTargetException exception = new InvocationTargetException(new IllegalStateException(reason));

		assertEquals("页面已发布，发布后插件执行失败：" + reason,
				HtmlUtils.htmlUnescape(TemplateController.publishPluginFailureMessage(exception)));
	}

	@Test
	public void escapesHtmlInAnUnwrappedErrorMessage() {
		Exception exception = new IllegalArgumentException("无效文件 <sitemap> & 路径");

		assertEquals("页面已发布，发布后插件执行失败：无效文件 &lt;sitemap&gt; &amp; 路径",
				TemplateController.publishPluginFailureMessage(exception));
	}

	@Test
	public void pointsToLogsWhenThePluginProvidesNoErrorMessage() {
		String expected = "页面已发布，发布后插件执行失败，请查看后台日志";

		assertEquals(expected, TemplateController.publishPluginFailureMessage(
				new InvocationTargetException(new IllegalStateException())));
		assertEquals(expected, TemplateController.publishPluginFailureMessage(new IllegalStateException("  ")));
	}
}
