package com.xnx3.wangmarket.admin.service.impl;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.beans.BeanUtils;

import com.baidu.ueditor.ConfigManager;
import com.xnx3.wangmarket.admin.util.SitePageUtil;
import com.xnx3.wangmarket.system.PublishUtil;

import cn.zvo.fileupload.framework.springboot.FileUpload;
import cn.zvo.fileupload.framework.springboot.FileUploadUtil;
import cn.zvo.fileupload.storage.local.LocalStorage;
import cn.zvo.fileupload.vo.UploadFileVO;

/**
 * 在 FileUpload 已处理完图片、生成最终文件名后同步站点附件。
 * 保留真实的第三方存储对象，存储类型识别、模板源文件及整站 HTML 各走原流程。
 */
public final class AttachmentFileUpload extends FileUpload {
	private static final Logger LOGGER = Logger.getLogger(AttachmentFileUpload.class.getName());
	private static final Pattern SITE_FILE = Pattern.compile("site/([1-9][0-9]*)/(.+)");
	private final Path root;
	private final SeparatedSitePublisher.AttachmentUpload remote;

	AttachmentFileUpload(Path root, SeparatedSitePublisher.AttachmentUpload remote) {
		this.root = root;
		this.remote = remote;
	}

	/** 编辑器默认会复制一次上传组件。统一使用同一实例，避免先打开过编辑器的用户漏同步。 */
	static synchronized void install() {
		FileUpload current = FileUploadUtil.fileupload;
		if (current instanceof AttachmentFileUpload) {
			return;
		}
		AttachmentFileUpload upload = new AttachmentFileUpload(Paths.get(SeparatedSitePublisher.WEB_ROOT),
				PublishUtil.getConfig().type == PublishUtil.TYPE_SEO ? SeparatedSitePublisher::uploadAttachment : null);
		BeanUtils.copyProperties(current, upload);
		upload.defaultIgnoreConstrands = current.defaultIgnoreConstrands;
		FileUploadUtil.fileupload = upload;
		ConfigManager.setFileUpload(upload);
	}

	/** 仅接受站点附件目录，避免同步页面、后台文件和插件自行管理的模板包。 */
	private static boolean attachment(String relative) {
		return SeparatedSitePublisher.AttachmentType.IMAGE.acceptsPath(relative);
	}

	@Override
	public UploadFileVO upload(String path, InputStream input, boolean ignoreConstraints) {
		Matcher file = SITE_FILE.matcher(path);
		if (input == null || getStorage() instanceof LocalStorage || !file.matches() || !attachment(file.group(2))) {
			return super.upload(path, input, ignoreConstraints);
		}
		String relative = file.group(2);
		Path staged = null;
		try {
			int siteId = Integer.parseInt(file.group(1));
			String error = SitePageUtil.relativePathError(relative, "附件路径");
			if (error != null) {
				throw new IOException(error);
			}
			// 用磁盘中转已处理的流，视频也只需固定大小的复制缓冲。云端成功后才发布副本。
			staged = Files.createTempFile("wangmarket-upload-", ".tmp");
			Files.copy(input, staged, StandardCopyOption.REPLACE_EXISTING);
			synchronized (SeparatedSitePublisher.siteLock(siteId)) {
				UploadFileVO result;
				try (InputStream content = Files.newInputStream(staged)) {
					result = super.upload(path, content, ignoreConstraints);
				}
				if (result.getResult() == UploadFileVO.SUCCESS) {
					Path siteRoot = root.resolve(file.group(1));
					if (remote == null) {
						publishLocal(staged, siteRoot, relative);
					} else {
						remote.put(staged, siteRoot.toString(), relative);
					}
				}
				return result;
			}
		} catch (Exception e) {
			LOGGER.log(Level.WARNING, "附件同步失败：" + path, e);
			UploadFileVO failure = new UploadFileVO();
			failure.setBaseVO(UploadFileVO.FAILURE, "附件同步失败，请重新上传");
			return failure;
		} finally {
			if (staged != null) {
				try {
					Files.deleteIfExists(staged);
				} catch (IOException e) {
					LOGGER.log(Level.WARNING, "清理附件临时文件失败", e);
				}
			}
		}
	}

	/** 控制器只有取得真实删除结果才能告诉用户删除成功。旧组件的 delete 方法会丢弃结果。 */
	public static boolean deleteCloudFile(int siteId, String fileName) {
		String key = "site/" + siteId + "/" + fileName;
		if (FileUploadUtil.fileupload instanceof AttachmentFileUpload) {
			return ((AttachmentFileUpload) FileUploadUtil.fileupload).deleteFile(key);
		}
		FileUploadUtil.fileupload.delete(key);
		return true;
	}

	/** 头图、轮播图等替换时也通过 FileUpload 删除旧对象，复用同一条删除路径。 */
	@Override
	public void delete(String key) {
		deleteFile(key);
	}

	private boolean deleteFile(String key) {
		Matcher file = SITE_FILE.matcher(key);
		if (getStorage() instanceof LocalStorage || !file.matches() || !attachment(file.group(2))) {
			super.delete(key);
			return true;
		}
		String relative = file.group(2);
		if (SitePageUtil.relativePathError(relative, "附件路径") != null) {
			return false;
		}
		try {
			int siteId = Integer.parseInt(file.group(1));
			synchronized (SeparatedSitePublisher.siteLock(siteId)) {
				com.xnx3.BaseVO result = getStorage().delete(key);
				if (result == null || result.getResult() != com.xnx3.BaseVO.SUCCESS) {
					LOGGER.warning("云端附件删除失败，保留网站副本：" + key);
					return false;
				}
				Path siteRoot = root.resolve(file.group(1));
				if (remote != null) {
					SeparatedSitePublisher.deleteAttachment(siteRoot.toString(), relative);
				} else {
					SitePageUtil.checkLocalPath(root + "/", file.group(1) + "/" + relative);
					Path target = siteRoot.resolve(relative);
					if (!Files.notExists(target) && !Files.isRegularFile(target, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
						throw new IOException("仅允许删除普通附件文件");
					}
					Files.deleteIfExists(target);
				}
			}
			return true;
		} catch (Exception e) {
			LOGGER.log(Level.WARNING, "删除附件失败：" + key, e);
			return false;
		}
	}

	/** 在站点目录创建临时文件以继承读取权限，复制完成后原子替换，保留失败前的旧文件。 */
	private static void publishLocal(Path source, Path siteRoot, String relative) throws IOException {
		SitePageUtil.checkLocalPath(siteRoot.getParent() + "/", siteRoot.getFileName() + "/" + relative);
		Path target = siteRoot.resolve(relative);
		Files.createDirectories(target.getParent());
		Path pending = target.resolveSibling(".upload-" + UUID.randomUUID());
		try {
			try (InputStream in = Files.newInputStream(source)) {
				Files.copy(in, pending);
			}
			Files.move(pending, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
		} finally {
			Files.deleteIfExists(pending);
		}
	}
}
