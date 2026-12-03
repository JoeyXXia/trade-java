package dev.commerceflow.trade.payments;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
@Component @Profile("database & payments")
public class PaymentProtocol {
 private final byte[] key;
 public PaymentProtocol(@Value("${commerceflow.payment.signing-key-base64}") String value){try{key=Base64.getDecoder().decode(value);}catch(IllegalArgumentException e){throw new IllegalArgumentException("Payment key must be base64");}if(key.length<32)throw new IllegalArgumentException("Payment key requires at least 32 bytes");}
 public String hash(byte[] value){try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value));}catch(NoSuchAlgorithmException e){throw new IllegalStateException(e);}}
 private String hmac(byte[] value){try{var mac=Mac.getInstance("HmacSHA256");mac.init(new SecretKeySpec(key,"HmacSHA256"));return HexFormat.of().formatHex(mac.doFinal(value));}catch(GeneralSecurityException e){throw new IllegalStateException(e);}}
 public String request(String method,String path,long time,String nonce,byte[] body){return hmac(("request-v1\n"+method+"\n"+path+"\n"+time+"\n"+nonce+"\n"+hash(body)).getBytes(StandardCharsets.UTF_8));}
 public String event(byte[] raw){byte[] prefix="event-v1\n".getBytes(StandardCharsets.UTF_8),value=new byte[prefix.length+raw.length];System.arraycopy(prefix,0,value,0,prefix.length);System.arraycopy(raw,0,value,prefix.length,raw.length);return hmac(value);}
 public boolean valid(byte[] raw,String signature){return signature!=null&&signature.matches("[a-f0-9]{64}")&&MessageDigest.isEqual(event(raw).getBytes(StandardCharsets.US_ASCII),signature.getBytes(StandardCharsets.US_ASCII));}
}
