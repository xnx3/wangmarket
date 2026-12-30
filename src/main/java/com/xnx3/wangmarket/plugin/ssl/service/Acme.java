package com.xnx3.wangmarket.plugin.ssl.service;

import java.io.IOException;
import java.io.StringReader;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyPair;
import java.security.Security;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.logging.Logger;

import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.shredzone.acme4j.Account;
import org.shredzone.acme4j.AccountBuilder;
import org.shredzone.acme4j.AcmeJsonResource;
import org.shredzone.acme4j.Authorization;
import org.shredzone.acme4j.Order;
import org.shredzone.acme4j.Session;
import org.shredzone.acme4j.Status;
import org.shredzone.acme4j.challenge.Http01Challenge;
import org.shredzone.acme4j.exception.AcmeException;
import org.shredzone.acme4j.exception.AcmeRetryAfterException;
import org.shredzone.acme4j.util.CSRBuilder;
import org.shredzone.acme4j.util.KeyPairUtils;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.xnx3.wangmarket.plugin.ssl.entity.SslCertificate;

/** 单个后台任务串行使用一个 ACME 账号。网站私钥按域名独立生成，账号密钥始终留在管理机。 */
class Acme {
    static final String DIRECTORY = "https://acme-v02.api.letsencrypt.org/directory";
    private static final Logger LOG = Logger.getLogger(Acme.class.getName());
    private static final ObjectMapper JSON = new ObjectMapper();
    private final Path root;
    private final Website website;
    private final String directory;
    private Account account;

    Acme(Path root, Website website, String directory) {
        this.root = root;
        this.website = website;
        this.directory = directory;
    }

    /** 签发后先保存完整材料。重启、SSH 中断和重新绑定均可从原文件恢复，避免重复下单。 */
    static final class Issued {
        public String key;
        public String chain;
        public long issued;
        public long expires;
        public long renew;
    }

    private void save(String name, byte[] bytes) throws IOException {
        Files.createDirectories(root, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        Path tmp = Files.createTempFile(root, ".ssl-", ".tmp",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        try {
            Files.write(tmp, bytes);
            Files.move(tmp, root.resolve(name), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private Account account() throws IOException, AcmeException {
        if (account == null) {
            if (Security.getProvider("BC") == null) {
                Security.addProvider(new BouncyCastleProvider());
            }
            Path file = root.resolve("_account.pem");
            KeyPair key;
            if (Files.exists(file)) {
                key = KeyPairUtils.readKeyPair(new StringReader(new String(Files.readAllBytes(file), StandardCharsets.US_ASCII)));
            } else {
                key = KeyPairUtils.createKeyPair(2048);
                save("_account.pem", pem(key).getBytes(StandardCharsets.US_ASCII));
            }
            Session session = new Session(directory);
            session.networkSettings().setTimeout(Duration.ofSeconds(30));
            account = new AccountBuilder().useKeyPair(key).agreeToTermsOfService().create(session);
        }
        return account;
    }

    private static String pem(KeyPair key) throws IOException {
        StringWriter writer = new StringWriter();
        KeyPairUtils.writeKeyPair(key, writer);
        return writer.toString();
    }

    // 域名同时用作文件名，数据库中的历史值也必须符合单一文件名约束。
    private static String filename(String domain) throws IOException {
        if (!domain.matches("[a-z0-9-]+(?:[.][a-z0-9-]+)+") || domain.length() > 253) {
            throw new IOException("证书域名格式错误");
        }
        return domain;
    }

    Issued existing(String domain) throws IOException {
        Path file = root.resolve(filename(domain));
        return Files.exists(file) ? JSON.readValue(Files.readAllBytes(file), Issued.class) : null;
    }

    void delete(String domain) throws IOException {
        Files.deleteIfExists(root.resolve(filename(domain)));
    }

    Issued issue(SslCertificate target) throws Exception {
        Order order = account().newOrder().domain(target.domain).create();
        Instant deadline = Instant.now().plusSeconds(240);
        for (Authorization auth : order.getAuthorizations()) {
            if (auth.getStatus() != Status.VALID) {
                validate(target, auth, deadline);
            }
        }
        while (order.getStatus() == Status.PENDING) {
            poll(order, deadline);
        }
        if (order.getStatus() != Status.READY) {
            throw new IOException("签发机构尚未批准此域名");
        }

        KeyPair key = KeyPairUtils.createKeyPair(2048);
        CSRBuilder request = new CSRBuilder();
        request.addDomain(target.domain);
        request.sign(key);
        order.execute(request.getEncoded());
        while (order.getStatus() != Status.VALID) {
            if (order.getStatus() == Status.INVALID) {
                throw new IOException("签发机构未通过证书请求");
            }
            poll(order, deadline);
        }
        X509Certificate cert = order.getCertificate().getCertificate();
        cert.checkValidity();
        if (!cert.getPublicKey().equals(key.getPublic())) {
            throw new IOException("签发证书与请求密钥不匹配");
        }
        Issued result = new Issued();
        StringWriter chain = new StringWriter();
        order.getCertificate().writeCertificate(chain);
        result.chain = chain.toString();
        result.key = pem(key);
        result.issued = Instant.now().getEpochSecond();
        result.expires = cert.getNotAfter().toInstant().getEpochSecond();
        // 按证书的实际寿命计算，签发周期缩短后仍能预留最后三分之一的续期窗口。
        result.renew = result.expires - (result.expires - result.issued) / 3;
        save(filename(target.domain), JSON.writeValueAsBytes(result));
        return result;
    }

    private void validate(SslCertificate target, Authorization auth, Instant deadline) throws Exception {
        Http01Challenge check = auth.findChallenge(Http01Challenge.class);
        if (check == null || !target.domain.equalsIgnoreCase(auth.getIdentifier().getDomain())) {
            throw new IOException("没有匹配此域名的 HTTP-01 验证");
        }
        website.challenge(target, check.getToken(), check.getAuthorization());
        try {
            check.trigger();
            while (auth.getStatus() == Status.PENDING) {
                poll(auth, deadline);
            }
            if (auth.getStatus() != Status.VALID) {
                throw new IOException("域名验证失败，请检查公网 80 端口及域名解析");
            }
        } finally {
            try {
                website.challenge(target, check.getToken(), "");
            } catch (IOException e) {
                LOG.warning("清理临时验证文件失败，网站访问服务将自动过期：" + target.domain);
            }
        }
    }

    /** 遵守机构返回的轮询时间。超出本次任务上限时将重试时间交给调度器。 */
    private void poll(AcmeJsonResource resource, Instant deadline) throws Exception {
        if (Instant.now().isAfter(deadline)) {
            throw new IOException("等待签发机构确认超时");
        }
        Thread.sleep(2000);
        try {
            resource.update();
        } catch (AcmeRetryAfterException later) {
            Instant retry = later.getRetryAfter();
            if (retry == null || retry.isAfter(deadline)) {
                throw later;
            }
            Thread.sleep(Math.max(0, Duration.between(Instant.now(), retry).toMillis()));
        }
    }
}
