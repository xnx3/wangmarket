package com.xnx3.wangmarket.system;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import com.xnx3.wangmarket.admin.entity.Site;

public class PublishUtilTest {
	@Test
	public void requiresABoundDomainForSeoAttachmentsOnly() {
		Site site = new Site();
		for (String domain : new String[] {null, "", " ", "../invalid"}) {
			site.setBindDomain(domain);
			assertEquals("SEO 分离发布请先绑定有效域名，再上传图片或附件",
					PublishUtil.getAttachmentUploadError(site, PublishUtil.TYPE_SEO));
			assertNull(PublishUtil.getAttachmentUploadError(site, PublishUtil.TYPE_WANGMARKET));
			assertNull(PublishUtil.getAttachmentUploadError(site, PublishUtil.TYPE_CUSTOM));
		}
		site.setBindDomain("example.test");
		assertNull(PublishUtil.getAttachmentUploadError(site, PublishUtil.TYPE_SEO));
	}

	@Test
	public void defaultsToCombinedWhenSettingIsMissing() {
		assertEquals(PublishUtil.TYPE_WANGMARKET, PublishUtil.parseDefaultPublishType(null));
	}

	@Test
	public void selectsCombinedMode() {
		assertEquals(PublishUtil.TYPE_WANGMARKET, PublishUtil.parseDefaultPublishType("combined"));
	}

	@Test
	public void selectsSeparatedMode() {
		assertEquals(PublishUtil.TYPE_SEO, PublishUtil.parseDefaultPublishType("separated"));
	}

	@Test
	public void rejectsUnknownMode() {
		IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
				() -> PublishUtil.parseDefaultPublishType("seperated"));
		assertTrue(error.getMessage().contains("wangmarket.deployment.mode"));
		assertTrue(error.getMessage().contains("combined"));
		assertTrue(error.getMessage().contains("separated"));
	}

	@Test
	public void rejectsEmptyMode() {
		assertThrows(IllegalArgumentException.class, () -> PublishUtil.parseDefaultPublishType(""));
	}

	@Test
	public void sitesWithDefaultStorageFollowTheGlobalDeploymentMode() {
		Site site = new Site();
		for (String storageType : new String[] {null, "", Site.GENERATE_HTML_STORAGE_TYPE_DEFAULT}) {
			site.setGenerateHtmlStorageType(storageType);
			assertEquals(PublishUtil.TYPE_WANGMARKET, PublishUtil.getPublishType(site, PublishUtil.TYPE_WANGMARKET));
			assertEquals(PublishUtil.TYPE_SEO, PublishUtil.getPublishType(site, PublishUtil.TYPE_SEO));
		}
	}

	@Test
	public void sitesWithCustomStorageKeepTheirOwnTargetInBothModes() {
		Site site = new Site();
		for (String storageType : new String[] {Site.GENERATE_HTML_STORAGE_TYPE_SFTP,
				Site.GENERATE_HTML_STORAGE_TYPE_FTP, Site.GENERATE_HTML_STORAGE_TYPE_OBS,
				Site.GENERATE_HTML_STORAGE_TYPE_LOCAL, "oss"}) {
			site.setGenerateHtmlStorageType(storageType);
			assertEquals(PublishUtil.TYPE_CUSTOM, PublishUtil.getPublishType(site, PublishUtil.TYPE_WANGMARKET));
			assertEquals(PublishUtil.TYPE_CUSTOM, PublishUtil.getPublishType(site, PublishUtil.TYPE_SEO));
		}
	}
}
