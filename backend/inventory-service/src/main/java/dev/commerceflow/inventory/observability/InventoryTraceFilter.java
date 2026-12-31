package dev.commerceflow.inventory.observability;

import jakarta.servlet.*;
import jakarta.servlet.http.*;
import java.io.IOException;
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.context.annotation.Profile;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

@Component @Profile("observability") @Order(Ordered.HIGHEST_PRECEDENCE)
public class InventoryTraceFilter extends OncePerRequestFilter {
    @Override protected void doFilterInternal(HttpServletRequest request,HttpServletResponse response,FilterChain chain)
            throws IOException,ServletException {
        String previous=MDC.get("traceId");MDC.put("traceId",UUID.randomUUID().toString());
        try { chain.doFilter(request,response); }
        finally {
            Object authenticated=request.getAttribute("inventory.authenticatedTrace");
            if(authenticated instanceof UUID trace) MDC.put("traceId",trace.toString());
            if(request.getRequestURI().startsWith("/internal/inventory/"))
                org.slf4j.LoggerFactory.getLogger(getClass()).info("phase=inventory_http status={}",response.getStatus());
            if(previous==null) MDC.remove("traceId");else MDC.put("traceId",previous);
        }
    }
}
