package dev.commerceflow.payment;
import java.io.*;
import java.util.*;
import jakarta.servlet.*;
import jakarta.servlet.http.*;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
@Component @Profile("provider")
public class ProviderAuthentication extends OncePerRequestFilter {
 private final ProviderSignatures signatures;private final JdbcTemplate jdbc;private final com.fasterxml.jackson.databind.ObjectMapper json;
 public ProviderAuthentication(ProviderSignatures signatures,JdbcTemplate jdbc,com.fasterxml.jackson.databind.ObjectMapper json){this.signatures=signatures;this.jdbc=jdbc;this.json=json;}
 @Override protected boolean shouldNotFilter(HttpServletRequest r){return !r.getRequestURI().startsWith("/api/provider/");}
 private void reject(HttpServletResponse response,int status,String code,String trace)throws IOException{response.setStatus(status);response.setContentType("application/json");json.writeValue(response.getOutputStream(),Map.of("code",code,"message","Provider request rejected","traceId",trace));}
 @Override protected void doFilterInternal(HttpServletRequest r,HttpServletResponse response,FilterChain chain)throws ServletException,IOException{
  String trace=UUID.randomUUID().toString();r.setAttribute("provider.trace",trace);response.setHeader("X-Trace-Id",trace);
  byte[] body=r.getInputStream().readNBytes(16385);if(body.length>16384||r.getQueryString()!=null){reject(response,400,"INVALID_REQUEST",trace);return;}
  String time=r.getHeader("X-Provider-Timestamp"),nonce=r.getHeader("X-Provider-Nonce"),signature=r.getHeader("X-Provider-Signature");long timestamp,now=java.time.Instant.now().getEpochSecond();
  try{timestamp=Long.parseLong(time);if(timestamp<now-60||timestamp>now+60||nonce==null||!nonce.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")||!signatures.equal(signatures.request(r.getMethod(),r.getRequestURI(),timestamp,nonce,body),signature)){reject(response,401,"INVALID_PROVIDER_SIGNATURE",trace);return;}}
  catch(NumberFormatException e){reject(response,401,"INVALID_PROVIDER_SIGNATURE",trace);return;}
  try{jdbc.update("DELETE FROM provider_request_nonce WHERE expires_epoch<? LIMIT 100",now);jdbc.update("INSERT INTO provider_request_nonce(nonce,expires_epoch) VALUES (?,?)",nonce,timestamp+61);}
  catch(org.springframework.dao.DuplicateKeyException e){reject(response,401,"PROVIDER_REQUEST_REPLAY",trace);return;}
  catch(org.springframework.dao.DataAccessException e){reject(response,503,"DEPENDENCY_UNAVAILABLE",trace);return;}
  chain.doFilter(new HttpServletRequestWrapper(r){
   @Override public ServletInputStream getInputStream(){var bytes=new ByteArrayInputStream(body);return new ServletInputStream(){public int read(){return bytes.read();}public boolean isFinished(){return bytes.available()==0;}public boolean isReady(){return true;}public void setReadListener(ReadListener listener){throw new UnsupportedOperationException("Synchronous provider API");}};}
   @Override public BufferedReader getReader(){return new BufferedReader(new InputStreamReader(getInputStream(),java.nio.charset.StandardCharsets.UTF_8));}
  },response);
 }
}
