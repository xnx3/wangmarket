package com.xnx3.wangmarket.admin.controller;

import static org.junit.Assert.assertEquals;
import java.util.HashMap;
import java.util.Map;
import org.junit.Test;

import com.xnx3.j2ee.vo.BaseVO;

public class InstallControllerTest {
	@Test
	public void directAndPublicAdminUseTheirOwnAddressAndPort() {
		String install = "http://127.0.0.1:8090/install/domainSetSave.do";
		assertEquals("http://127.0.0.1:8090/", InstallController_.adminUrl(true, install, "example.com", 80));
		assertEquals("http://admin.example.com/", InstallController_.adminUrl(false, install, "example.com", 80));
		assertEquals("http://admin.example.com:8088/", InstallController_.adminUrl(false, install, "example.com", 8088));
	}

	@Test
	public void completedInstallationRejectsBothModesBeforeConnectingOrSaving() {
		InstallController_ controller = new InstallController_();
		Map<String, String> form = new HashMap<>();
		form.put("action", "test");
		for (String mode : new String[] {"combined", "separated"}) {
			form.put("mode", mode);
			BaseVO result = controller.configureDeployment(null, form);
			assertEquals(BaseVO.FAILURE, result.getResult());
		}
	}
}
