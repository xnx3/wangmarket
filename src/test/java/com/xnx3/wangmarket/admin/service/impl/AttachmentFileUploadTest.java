package com.xnx3.wangmarket.admin.service.impl;

import static org.junit.Assert.*;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.springframework.util.StreamUtils;

import com.baidu.ueditor.ConfigManager;
import com.baidu.ueditor.upload.StorageManager;
import com.xnx3.BaseVO;
import com.xnx3.j2ee.util.AttachmentUtil;

import cn.zvo.fileupload.StorageInterface;
import cn.zvo.fileupload.bean.SubFileBean;
import cn.zvo.fileupload.framework.springboot.FileUpload;
import cn.zvo.fileupload.framework.springboot.FileUploadUtil;
import cn.zvo.fileupload.vo.StorageConfigVO;
import cn.zvo.fileupload.vo.UploadFileVO;

public class AttachmentFileUploadTest {
	@Rule public TemporaryFolder temp = new TemporaryFolder();
	private final Cloud cloud = new Cloud();
	private static final String DOMAIN = "https://cdn.example/";
	private static final byte[] VIDEO = {0, 1, 2, -1};

	/** 模拟第三方存储返回值，读回云端文件会直接使测试失败。 */
	private static class Cloud implements StorageInterface {
		final Map<String, byte[]> files = new HashMap<>();
		boolean reject;

		public UploadFileVO upload(String key, InputStream input) {
			UploadFileVO result = new UploadFileVO();
			result.setPath(key);
			if (reject) {
				result.setBaseVO(BaseVO.FAILURE, "上传失败");
				return result;
			}
			try {
				files.put(key, StreamUtils.copyToByteArray(input));
			} catch (IOException e) {
				throw new AssertionError(e);
			}
			result.setResult(BaseVO.SUCCESS);
			return result;
		}

		public BaseVO delete(String key) {
			if (reject) return BaseVO.failure("云端拒绝删除");
			files.remove(key);
			return BaseVO.success();
		}

		public InputStream get(String key) { throw new AssertionError("禁止从云端重新下载"); }
		public void copyFile(String from, String to) { throw new AssertionError(); }
		public List<SubFileBean> getSubFileList(String path) { throw new AssertionError(); }
		public long getSize(String path) { throw new AssertionError(); }
		public BaseVO createFolder(String path) { throw new AssertionError(); }
		public StorageConfigVO config() { throw new AssertionError(); }
	}

	private AttachmentFileUpload uploader(SeparatedSitePublisher.AttachmentUpload remote) {
		AttachmentFileUpload files = new AttachmentFileUpload(temp.getRoot().toPath(), remote);
		files.setDomain(DOMAIN);
		files.setStorage(cloud);
		files.setAllowUploadSuffix("jpg|mp4|txt");
		return files;
	}

	@Test
	public void editorAndBackendPreserveUrlAndDeleteOnlyOneCloudConfirmedFile() throws Exception {
		FileUpload original = FileUploadUtil.fileupload;
		cn.zvo.fileupload.FileUpload editor = ConfigManager.fileupload;
		try {
			FileUpload files = uploader(null);
			FileUploadUtil.fileupload = files;
			ConfigManager.setFileUpload(files);
			String name = "news/video/test.mp4";
			String key = "site/15/" + name;
			UploadFileVO result = StorageManager.saveFileByInputStream(new ByteArrayInputStream(VIDEO), "/" + key);
			assertEquals(result.getInfo(), BaseVO.SUCCESS, result.getResult());
			assertEquals(DOMAIN + key, result.getUrl());
			Path target = temp.getRoot().toPath().resolve("15/" + name);
			assertArrayEquals(VIDEO, Files.readAllBytes(target));
			assertArrayEquals(VIDEO, cloud.files.get(key));
			AttachmentUtil.put("site/16/" + name, new ByteArrayInputStream(VIDEO));
			cloud.reject = true;
			assertFalse(AttachmentFileUpload.deleteCloudFile(15, name));
			assertTrue(Files.exists(target));
			assertEquals(BaseVO.FAILURE, files.upload(key, new ByteArrayInputStream(new byte[]{9})).getResult());
			assertArrayEquals(VIDEO, Files.readAllBytes(target));
			cloud.reject = false;
			assertFalse(AttachmentFileUpload.deleteCloudFile(15, "news/../../16/" + name));
			assertTrue(AttachmentFileUpload.deleteCloudFile(15, name));
			assertFalse(Files.exists(target));
			assertFalse(cloud.files.containsKey(key));
			assertArrayEquals(VIDEO, Files.readAllBytes(temp.getRoot().toPath().resolve("16/" + name)));
		} finally {
			ConfigManager.setFileUpload(editor);
			FileUploadUtil.fileupload = original;
		}
	}

	@Test
	public void remoteUsesOriginalObjectPathAndKeepsCloudOnFailure() {
		FileUpload files = uploader((source, root, path) -> {
			assertTrue(root.endsWith("17"));
			assertEquals("news/file/manual.txt", path);
			assertArrayEquals(VIDEO, Files.readAllBytes(source));
			throw new IOException("模拟远程磁盘已满");
		});
		String key = "site/17/news/file/manual.txt";
		UploadFileVO result = files.upload(key, new ByteArrayInputStream(VIDEO));
		assertEquals(BaseVO.FAILURE, result.getResult());
		assertEquals("附件同步失败，请重新上传", result.getInfo());
		assertArrayEquals(VIDEO, cloud.files.get(key));
	}

	@Test
	public void replaceAndFailureProtectExistingFiles() throws Exception {
		FileUpload files = uploader(null);
		String key = "site/2/images/qr.jpg";
		files.upload(key, new ByteArrayInputStream(VIDEO));
		byte[] replacement = {6, 7};
		files.upload(key, new ByteArrayInputStream(replacement));
		Path root = temp.getRoot().toPath().resolve("2");
		assertArrayEquals(replacement, Files.readAllBytes(root.resolve("images/qr.jpg")));
		Files.write(root.resolve("news"), VIDEO);
		String blocked = "site/2/news/file/a.txt";
		assertEquals(BaseVO.FAILURE, files.upload(blocked, new ByteArrayInputStream(replacement)).getResult());
		assertArrayEquals(replacement, cloud.files.get(blocked));
		assertArrayEquals(VIDEO, Files.readAllBytes(root.resolve("news")));
		files.upload("site/2/index.html", new ByteArrayInputStream(VIDEO), true);
		assertFalse(Files.exists(root.resolve("index.html")));
	}

	@Test
	public void installationRetainsStorageAndBindsEditorOnce() {
		FileUpload original = FileUploadUtil.fileupload;
		cn.zvo.fileupload.FileUpload editor = ConfigManager.fileupload;
		try {
			FileUpload current = new FileUpload();
			current.setStorage(cloud);
			current.setDomain(DOMAIN);
			current.setAllowUploadSuffix("mp4|txt");
			FileUploadUtil.fileupload = current;
			AttachmentFileUpload.install();
			FileUpload installed = FileUploadUtil.fileupload;
			AttachmentFileUpload.install();
			assertSame(installed, FileUploadUtil.fileupload);
			assertSame(installed, ConfigManager.getFileUpload());
			assertSame(cloud, installed.getStorage());
			assertEquals(DOMAIN, installed.getDomain());
			assertArrayEquals(current.getAllowUploadSuffixs(), installed.getAllowUploadSuffixs());
		} finally {
			ConfigManager.setFileUpload(editor);
			FileUploadUtil.fileupload = original;
		}
	}
}
