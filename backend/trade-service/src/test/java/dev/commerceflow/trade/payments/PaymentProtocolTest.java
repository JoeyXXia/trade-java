package dev.commerceflow.trade.payments;
import org.junit.jupiter.api.Test;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import static org.assertj.core.api.Assertions.*;
class PaymentProtocolTest {
 @Test void signatureBindsExactBytesAndSeparatesRequestDomain(){var p=new PaymentProtocol(Base64.getEncoder().encodeToString(new byte[32]));byte[] raw="{\"orderId\":\"42\"}".getBytes(StandardCharsets.UTF_8);String signature=p.event(raw);assertThat(p.valid(raw,signature)).isTrue();assertThat(p.valid("{}".getBytes(StandardCharsets.UTF_8),signature)).isFalse();assertThat(p.valid(raw,null)).isFalse();assertThat(p.valid(raw,"0".repeat(64))).isFalse();assertThat(p.request("POST","/callback",1,"nonce",raw)).isNotEqualTo(signature);}
 @Test void shortOrMalformedKeysFailAtConfiguration(){assertThatThrownBy(()->new PaymentProtocol("invalid!")).isInstanceOf(IllegalArgumentException.class);assertThatThrownBy(()->new PaymentProtocol("YQ==")).isInstanceOf(IllegalArgumentException.class);}
}
