package dev.commerceflow.trade.flashsale;

import dev.commerceflow.trade.identity.ApiErrors.ErrorBody;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.*;
import jakarta.servlet.http.*;
import java.io.IOException;
import java.util.regex.Pattern;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.filter.OncePerRequestFilter;

/** Installed inside the security chain, after JWT verification and before the account SQL lookup. */
public class FlashSaleEntryFilter extends OncePerRequestFilter {
    private static final Pattern WRITES=Pattern.compile("/api/flash-sales/[^/]+/attempts/?|/api/flash-sale-attempts/[^/]+/(checkout|orders|admission)/?");
    private static final ObjectMapper JSON=new ObjectMapper();
    private final FlashSaleLoadPolicy policy;
    public FlashSaleEntryFilter(FlashSaleLoadPolicy policy) {this.policy=policy;}
    @Override protected boolean shouldNotFilter(HttpServletRequest request) {
        return !"POST".equals(request.getMethod()) || !WRITES.matcher(request.getServletPath()).matches()
                || !(SecurityContextHolder.getContext().getAuthentication() instanceof JwtAuthenticationToken);
    }
    @Override protected void doFilterInternal(HttpServletRequest request,HttpServletResponse response,FilterChain chain)
            throws ServletException,IOException {
        if(!policy.tryEnter()) {
            response.setStatus(429);response.setHeader("Retry-After","1");response.setContentType("application/json");
            JSON.writeValue(response.getWriter(),new ErrorBody("FLASH_SALE_BUSY","Retry the original request after Retry-After"));
            return;
        }
        try {chain.doFilter(request,response);} finally {policy.leave();}
    }
}
