package com.xnx3.wangmarket.domain;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import com.xnx3.j2ee.vo.BaseVO;
import com.xnx3.wangmarket.admin.service.impl.SeoDomainBinding;

/** 用独立目录模拟两次升级，验证仅本次启动的完整同步可以确认交接。 */
public class InitLoadDomainByDBTest {
	@Rule
	public TemporaryFolder directory = new TemporaryFolder();

	@Test
	public void onlySuccessfulStartupConfirmsTheCurrentUpgrade() throws IOException {
		Path previous = directory.newFile("previous").toPath();
		Path marker = directory.getRoot().toPath().resolve("current");
		BaseVO ok = BaseVO.success();
		BaseVO failed = BaseVO.failure("同步失败");
		InitLoadDomainByDB.syncOnStartup(binding(failed, ok), marker.toString());
		assertFalse(Files.exists(marker));
		InitLoadDomainByDB.syncOnStartup(binding(ok, failed), marker.toString());
		assertFalse(Files.exists(marker));

		// 普通启动和已有旧标记均不能代替本次升级的同步结果。
		InitLoadDomainByDB.syncOnStartup(binding(ok, ok), null);
		assertFalse(Files.exists(marker));
		InitLoadDomainByDB.syncOnStartup(binding(ok, ok), marker.toString());
		assertTrue(Files.isRegularFile(marker));
		assertTrue(Files.isRegularFile(previous));
	}

	private SeoDomainBinding binding(BaseVO system, BaseVO sites) {
		return new SeoDomainBinding(null, null) {
			@Override
			public BaseVO syncSystem() {
				return system;
			}

			@Override
			public BaseVO syncAll() {
				return sites;
			}
		};
	}
}
