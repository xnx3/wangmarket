package com.xnx3.wangmarket.admin.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Set;

import com.xnx3.wangmarket.admin.entity.Site;
import com.xnx3.wangmarket.admin.service.impl.SeoDomainBinding;

import org.junit.Test;

public class DomainUtilTest {
	@Test
	public void mergesAllAssignedDomainsAndAliasesInPreviewOrder() {
		assertEquals(Arrays.asList("www.example.com", "s42.example.com", "s42.backup.cn", "alias.cn"),
				new ArrayList<>(DomainUtil.domains("WWW.example.com", "s42", "example.com, ,backup.cn",
						Arrays.asList("alias.cn", "WWW.example.com.", "s42.backup.cn"))));
		assertTrue(DomainUtil.domains("", "s42", "", Collections.emptyList()).isEmpty());
		assertEquals(Collections.singleton("alias.cn"),
				DomainUtil.domains(null, null, "example.com", Collections.singleton("Alias.CN.")));
	}

	@Test
	public void previewFallsBackToAnAvailableDomainOfThisSite() {
		Site site = new Site();
		site.setId(220);
		site.setDomain("s220");
		site.setBindDomain("Same.Test.");
		SeoDomainBinding binding = new SeoDomainBinding(null, null) {
			@Override
			public void removeSkippedDomains(int siteId, Set<String> names) {
				assertEquals(220, siteId);
				names.remove("same.test");
			}

			@Override
			public List<String> aliases(int siteId) {
				return Arrays.asList("same.test", "other.test");
			}
		};
		assertEquals("s220.assigned.test", DomainUtil.getDomain(site, "assigned.test", binding));
		assertEquals("other.test", DomainUtil.getDomain(site, "", binding));
	}

	@Test
	public void websiteUrlUsesTheWebsitePortAndRequiresADomain() {
		assertEquals("http://example.com/", DomainUtil.websiteUrl("example.com", 80));
		assertEquals("http://s1.example.com:8090/", DomainUtil.websiteUrl("s1.example.com", 8090));
		assertEquals("", DomainUtil.websiteUrl("", 8090));
	}
}
