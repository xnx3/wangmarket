package com.xnx3.wangmarket.system;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import com.xnx3.wangmarket.admin.entity.Site;

public class DeploymentModeTest {
	@Test
	public void defaultsToCombinedWhenSettingIsMissing() {
		assertFalse(DeploymentMode.parseMode(null));
	}

	@Test
	public void selectsCombinedMode() {
		assertFalse(DeploymentMode.parseMode("combined"));
	}

	@Test
	public void selectsSeparatedMode() {
		assertTrue(DeploymentMode.parseMode("separated"));
	}

	@Test
	public void rejectsUnknownMode() {
		IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
				() -> DeploymentMode.parseMode("seperated"));
		assertTrue(error.getMessage().contains("wangmarket.deployment.mode"));
		assertTrue(error.getMessage().contains("combined"));
		assertTrue(error.getMessage().contains("separated"));
	}

	@Test
	public void rejectsEmptyMode() {
		assertThrows(IllegalArgumentException.class, () -> DeploymentMode.parseMode(""));
	}

	@Test
	public void sitesWithDefaultStorageFollowTheGlobalDeploymentMode() {
		Site site = new Site();
		for (String storageType : new String[] {null, "", Site.GENERATE_HTML_STORAGE_TYPE_DEFAULT}) {
			site.setGenerateHtmlStorageType(storageType);
			assertFalse(DeploymentMode.hasCustomPublishTarget(site));
			assertFalse(DeploymentMode.usesSeoPublisher(site, false));
			assertTrue(DeploymentMode.usesSeoPublisher(site, true));
		}
	}

	@Test
	public void sitesWithCustomStorageKeepTheirOwnTargetInBothModes() {
		Site site = new Site();
		for (String storageType : new String[] {Site.GENERATE_HTML_STORAGE_TYPE_SFTP,
				Site.GENERATE_HTML_STORAGE_TYPE_FTP, Site.GENERATE_HTML_STORAGE_TYPE_OBS,
				Site.GENERATE_HTML_STORAGE_TYPE_LOCAL, "oss"}) {
			site.setGenerateHtmlStorageType(storageType);
			assertTrue(DeploymentMode.hasCustomPublishTarget(site));
			assertFalse(DeploymentMode.usesSeoPublisher(site, false));
			assertFalse(DeploymentMode.usesSeoPublisher(site, true));
		}
	}
}
