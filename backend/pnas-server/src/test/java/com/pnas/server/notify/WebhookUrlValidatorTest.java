package com.pnas.server.notify;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.pnas.server.common.PnasProperties;
import com.pnas.server.common.error.BusinessException;
import com.pnas.server.notify.domain.NotificationLevel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WebhookUrlValidatorTest {

    private final WebhookUrlValidator validator = new WebhookUrlValidator(InetAddress::getAllByName);

    @ParameterizedTest
    @ValueSource(strings = {"file:///local", "ftp://8.8.8.8", "http://user@8.8.8.8",
        "http://", "http:/no-host", "http://8.8.8.8:65536"})
    void requiresHttpHostWithNoUserInfoAndAValidPort(String url) {
        assertThatThrownBy(() -> validator.validate(url, true)).isInstanceOf(BusinessException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "0.0.0.0", "0.1.2.3", "127.0.0.1", "10.1.2.3", "172.16.0.1", "192.168.1.2", "169.254.1.1",
        "100.64.0.1", "100.127.255.255", "192.0.0.1", "192.0.2.1", "198.18.0.1", "198.19.255.255",
        "198.51.100.1", "203.0.113.1", "224.0.0.1", "240.0.0.1", "255.255.255.255",
        "[::]", "[::1]", "[fe80::1]", "[fec0::1]", "[ff02::1]", "[fc00::1]", "[fd12::1]", "[::ffff:127.0.0.1]"
    })
    void rejectsNonPublicAddressesByDefault(String address) {
        assertThatThrownBy(() -> validator.validate("http://" + address, false))
            .isInstanceOf(BusinessException.class);
    }

    @Test
    void rejectsMixedDnsAnswersWhenAnyAddressIsPrivate() {
        WebhookUrlValidator mixed = new WebhookUrlValidator(host -> new InetAddress[]{
            InetAddress.getByName("8.8.8.8"), InetAddress.getByName("10.0.0.5")
        });
        assertThatThrownBy(() -> mixed.validate("https://receiver.example", false))
            .isInstanceOf(BusinessException.class);
    }

    @Test
    void rejectsMissingDnsAnswersEvenWithPrivateAddressesEnabled() {
        WebhookUrlValidator empty = new WebhookUrlValidator(host -> new InetAddress[0]);
        assertThatThrownBy(() -> empty.validate("https://receiver.example", true))
            .isInstanceOf(BusinessException.class);
    }

    @Test
    void evaluatesEmbeddedIpv4EvenWhenResolverReturnsAnInet6Address() throws Exception {
        byte[] mapped = new byte[16];
        mapped[10] = mapped[11] = (byte) 0xff;
        mapped[12] = 100;
        mapped[13] = 64;
        mapped[15] = 1;
        InetAddress address = Inet6Address.getByAddress(null, mapped, -1);
        WebhookUrlValidator mappedDns = new WebhookUrlValidator(host -> new InetAddress[]{address});
        assertThatThrownBy(() -> mappedDns.validate("https://receiver.example", false))
            .isInstanceOf(BusinessException.class);
    }

    @Test
    void allowsPublicAddressesAndAllowsLoopbackOnlyWhenExplicitlyEnabled() {
        for (String url : new String[]{"http://8.8.8.8:80/in", "https://[2606:4700::1111]/in"}) {
            assertThat(validator.validate(url, false)).isEqualTo(URI.create(url));
        }
        assertThat(validator.validate("http://127.0.0.1:8080", true).getHost()).isEqualTo("127.0.0.1");
    }

    @Test
    void rejectsDeliveryWhenDnsBecomesPrivateAfterInitialValidation() throws Exception {
        AtomicReference<InetAddress> resolved = new AtomicReference<>(InetAddress.getByName("8.8.8.8"));
        WebhookUrlValidator changingDns = new WebhookUrlValidator(host -> new InetAddress[]{resolved.get()});
        String url = "https://receiver.invalid";
        changingDns.validate(url, false);
        resolved.set(InetAddress.getByName("10.0.0.5"));

        var properties = new PnasProperties(null, null, null, null, null);
        var sender = new WebhookSender(changingDns, new ObjectMapper(), properties);
        try {
            var config = new WebhookConfig(true, url, "test-secret", NotificationLevel.WARN);
            var payload = new WebhookSender.Payload("test", UUID.randomUUID(), NotificationLevel.INFO,
                "WEBHOOK", "Test", "", Instant.now().toString());

            assertThat(sender.send(config, payload, false))
                .isEqualTo(new WebhookSender.Result(false, null, "Webhook 主机解析到了受限地址"));
        } finally {
            sender.close();
        }
    }
}
