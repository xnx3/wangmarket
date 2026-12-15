package com.xnx3.wangmarket.admin.init;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.File;

import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockServletContext;

import com.baidu.ueditor.ActionEnter;

/** 通过组件 JSP 使用的统一入口验证 Wangmarket 的注册和响应格式。 */
public class UEditorInitializerTest {
	private final MockServletContext context = new MockServletContext();
	private final MockHttpServletRequest request = new MockHttpServletRequest(context);
	private final MockHttpServletResponse response = new MockHttpServletResponse();
	private final String root = new File("src/main/resources").getAbsolutePath() + File.separator;

	@Before
	public void registerHandler() {
		new UEditorInitializer().setServletContext(context);
		request.setRequestURI("/module/ueditor/jsp/controller.jsp");
	}

	@Test
	public void usesWangmarketHandlerForEditorRequests() {
		// 涂鸦提示只在 Wangmarket 中提供，可区分站点处理器和组件默认处理器。
		request.setParameter("action", "uploadscrawl");
		JSONObject result = new JSONObject(ActionEnter.handle(request, response, root));
		assertEquals("涂鸦功能已移除，请使用图片上传", result.getString("state"));
		assertEquals("application/json; charset=UTF-8", response.getContentType());
		assertEquals("nosniff", response.getHeader("X-Content-Type-Options"));
	}

	@Test
	public void returnsEditorConfigThroughJsonp() {
		request.setParameter("action", "config");
		request.setParameter("callback", "editorCallback");
		String result = ActionEnter.handle(request, response, root);
		assertTrue(result.startsWith("editorCallback(") && result.endsWith(");"));
		JSONObject config = new JSONObject(result.substring("editorCallback(".length(), result.length() - 2));
		assertEquals("uploadimage", config.getString("imageActionName"));
		assertEquals("application/javascript; charset=UTF-8", response.getContentType());
		assertEquals("nosniff", response.getHeader("X-Content-Type-Options"));
	}
}
