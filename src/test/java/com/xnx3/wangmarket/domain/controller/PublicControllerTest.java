package com.xnx3.wangmarket.domain.controller;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;

import org.junit.Test;
import org.springframework.web.bind.annotation.RequestMapping;

public class PublicControllerTest {
	@Test
	public void onlyAdminHomeForwardsToLogin() throws Exception {
		RequestMapping mapping = PublicController.class.getMethod("index").getAnnotation(RequestMapping.class);
		assertArrayEquals(new String[] {"/", "/index.html"}, mapping.value());
		assertEquals("forward:/login.do", new PublicController().index());
	}
}
