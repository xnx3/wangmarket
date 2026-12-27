package com.xnx3.wangmarket.admin.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;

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
}
