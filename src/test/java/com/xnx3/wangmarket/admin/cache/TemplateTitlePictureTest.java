package com.xnx3.wangmarket.admin.cache;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class TemplateTitlePictureTest {
	@Test
	public void emptyPictureHasNoDefaultImageOrDirectory() {
		for (String empty : new String[] {null, "", " "}) {
			assertEquals("", TemplateCMS.titlePicture(empty));
		}
		assertEquals("news/a.jpg", TemplateCMS.titlePicture("a.jpg"));
		for (String prefix : new String[] {"//", "http://", "https://"}) {
			String url = prefix + "cdn.example/news/a.jpg";
			assertEquals(url, TemplateCMS.titlePicture(url));
		}
	}
}
