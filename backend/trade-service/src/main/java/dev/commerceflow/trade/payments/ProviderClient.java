package dev.commerceflow.trade.payments;

import java.net.URI;
import java.net.http.*;
import java.time.*;
import java.util.*;
import com.fasterxml.jackson.databind.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import static dev.commerceflow.trade.payments.PaymentTypes.*;

@Component @Profile("database & payments")
public class ProviderClient {
 private final URI base; private final PaymentProtocol protocol; private final ObjectMapper json;
 private final HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
 public ProviderClient(@Value("${commerceflow.payment.provider-url}") String url,PaymentProtocol protocol,ObjectMapper json){
  base=URI.create(url);this.protocol=protocol;this.json=json;
  if(!Set.of("http","https").contains(base.getScheme())||base.getHost()==null||base.getUserInfo()!=null||base.getQuery()!=null||base.getFragment()!=null||!(base.getPath().isEmpty()||base.getPath().equals("/")))throw new IllegalArgumentException("Provider URL must be an HTTP origin");
 }
 public JsonNode request(String method,String path,byte[] body){
  long time=Instant.now().getEpochSecond();String nonce=UUID.randomUUID().toString();
  var request=HttpRequest.newBuilder(base.resolve(path)).timeout(Duration.ofSeconds(5)).header("Content-Type","application/json")
   .header("X-Provider-Timestamp",Long.toString(time)).header("X-Provider-Nonce",nonce).header("X-Provider-Signature",protocol.request(method,path,time,nonce,body))
   .method(method,HttpRequest.BodyPublishers.ofByteArray(body)).build();
  try{var response=http.send(request,HttpResponse.BodyHandlers.ofInputStream());try(var stream=response.body()){
   byte[] bytes=stream.readNBytes(32769);if(response.statusCode()==404)throw new RemoteMissing();if(response.statusCode()==409)throw new Conflict("PROVIDER_CONFLICT");
   if(response.statusCode()<200||response.statusCode()>299||bytes.length>32768)throw new Unavailable();
   var value=json.readTree(bytes);if(value==null||!value.isObject())throw new Unavailable();return value;
  }}catch(InterruptedException e){Thread.currentThread().interrupt();throw new Unavailable();}catch(java.io.IOException e){throw new Unavailable();}
 }
 public JsonNode pay(Prepared p){
  String path="/api/provider/intents/"+p.intentId();byte[] body;
  try{body=json.writeValueAsBytes(Map.of("orderId",Long.toString(p.orderId()),"amountCents",p.amountCents(),"currency","CNY"));}catch(java.io.IOException e){throw new IllegalStateException(e);}
  var view=request("PUT",path,body);verify(view,p);
  if(view.path("state").asText().equals("OPEN")){view=request("POST",path+"/pay",new byte[0]);verify(view,p);}
  if(!view.path("state").asText().equals("PAID"))throw new Conflict("PROVIDER_NOT_PAID");return view.path("receipt");
 }
 private void verify(JsonNode v,Prepared p){if(!v.path("id").asText().equals(p.intentId())||!v.path("orderId").asText().equals(Long.toString(p.orderId()))||!v.path("amountCents").asText().equals(p.amountCents())||!v.path("currency").asText().equals("CNY"))throw new Conflict("PROVIDER_DETAILS_MISMATCH");}
}
