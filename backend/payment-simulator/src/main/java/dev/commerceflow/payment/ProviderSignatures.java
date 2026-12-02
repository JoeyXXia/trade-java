package dev.commerceflow.payment;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
@Component @Profile("provider")
public class ProviderSignatures {
 private final byte[] key;
 public ProviderSignatures(@Value("${provider.signing-key-base64}") String encoded){byte[] decoded;try{decoded=Base64.getDecoder().decode(encoded);}catch(IllegalArgumentException e){throw new IllegalArgumentException("Provider signing key must be base64");}if(decoded.length<32)throw new IllegalArgumentException("Provider signing key requires at least 32 bytes");key=decoded.clone();}
 private String hmac(String value){try{var mac=Mac.getInstance("HmacSHA256");mac.init(new SecretKeySpec(key,"HmacSHA256"));return HexFormat.of().formatHex(mac.doFinal(value.getBytes(StandardCharsets.UTF_8)));}catch(GeneralSecurityException e){throw new IllegalStateException(e);}}
 public String request(String method,String path,long timestamp,String nonce,byte[] body){try{return hmac("request-v1\n"+method+"\n"+path+"\n"+timestamp+"\n"+nonce+"\n"+HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body)));}catch(NoSuchAlgorithmException e){throw new IllegalStateException(e);}}
 public String event(String payload){return hmac("event-v1\n"+payload);}
 public boolean equal(String expected,String actual){return actual!=null&&actual.matches("[a-f0-9]{64}")&&MessageDigest.isEqual(expected.getBytes(StandardCharsets.US_ASCII),actual.getBytes(StandardCharsets.US_ASCII));}
}
