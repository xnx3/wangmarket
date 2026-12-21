package com.xnx3.wangmarket.domain.controller;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

import com.xnx3.wangmarket.admin.entity.Site;
import com.xnx3.wangmarket.domain.bean.SimpleSite;

public class PublicControllerTest {
	// 固定到期时间，精确验证截止前后各一秒的访问结果。
	private static final int EXPIRES_AT = 1800000000;

	@Test
	public void frozenSiteShowsFreezeReasonBeforeExpiry() {
		SimpleSite site = new SimpleSite();
		site.setState(Site.STATE_FREEZE);
		site.setExpiretime(EXPIRES_AT);

		assertEquals("网站已冻结", PublicController.getPauseReason(site, EXPIRES_AT - 1));
	}

	@Test
	public void expiryStartsAtTheExactDeadline() {
		SimpleSite site = new SimpleSite();
		site.setState(Site.STATE_NORMAL);
		site.setExpiretime(EXPIRES_AT);

		assertNull(PublicController.getPauseReason(site, EXPIRES_AT - 1));
		assertEquals("网站已到期", PublicController.getPauseReason(site, EXPIRES_AT));
		assertEquals("网站已到期", PublicController.getPauseReason(site, EXPIRES_AT + 1));
	}

	@Test
	public void freezeTakesPriorityUntilAnExpiredSiteIsUnfrozen() {
		SimpleSite site = new SimpleSite();
		site.setState(Site.STATE_FREEZE);
		site.setExpiretime(EXPIRES_AT);
		assertEquals("网站已冻结", PublicController.getPauseReason(site, EXPIRES_AT + 1));

		// 解冻只解除人工限制，站点仍需续费才能恢复访问。
		site.setState(Site.STATE_NORMAL);
		assertEquals("网站已到期", PublicController.getPauseReason(site, EXPIRES_AT + 1));
	}

	@Test
	public void missingOrNonPositiveExpiryAllowsAccess() {
		SimpleSite site = new SimpleSite();
		site.setState(Site.STATE_NORMAL);

		// 旧站点可能使用空值、零或负数表示未设置有效期。
		site.setExpiretime(null);
		assertNull(PublicController.getPauseReason(site, EXPIRES_AT));
		site.setExpiretime(0);
		assertNull(PublicController.getPauseReason(site, EXPIRES_AT));
		site.setExpiretime(-1);
		assertNull(PublicController.getPauseReason(site, EXPIRES_AT));
	}
}
