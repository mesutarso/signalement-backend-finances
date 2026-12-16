package cd.gouv.finances.signalements.access.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.web.filter.OncePerRequestFilter;

/** Rejects an existing session after its account loses access or changes role. */
public class AccountSessionFilter extends OncePerRequestFilter {

    private final UserDetailsService userDetailsService;

    public AccountSessionFilter(UserDetailsService userDetailsService) {
        this.userDetailsService = userDetailsService;
    }

    private static final String LAST_ACTIVITY = AccountSessionFilter.class.getName() + ".activity";
    private static final long IDLE_MS = java.time.Duration.ofMinutes(30).toMillis();
    private static final long MAX_MS = java.time.Duration.ofHours(2).toMillis();

    private boolean withinSessionLimit(HttpServletRequest request, AccountUserDetails principal) {
        var session = request.getSession(false);
        if (session == null || !principal.hasPermission("payment.read")) return true;
        var now = System.currentTimeMillis();
        var created = session.getCreationTime();
        var last = session.getAttribute(LAST_ACTIVITY) instanceof Long value ? value : created;
        if (now - created >= MAX_MS || now - last >= IDLE_MS) return false;
        session.setMaxInactiveInterval((int) (IDLE_MS / 1000));
        // Background polling must not extend the financial session.
        switch (request.getRequestURI().substring(request.getContextPath().length())) {
            case "/api/auth", "/api/auth/csrf", "/api/report-updates", "/api/payment-transfers/webhook-health" -> { }
            default -> session.setAttribute(LAST_ACTIVITY, now);
        }
        return true;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication != null && authentication.getPrincipal() instanceof AccountUserDetails principal) {
            boolean valid;
            try {
                var current = userDetailsService.loadUserByUsername(principal.getUsername());
                valid = withinSessionLimit(request, principal) && current.isEnabled() && current.isAccountNonLocked()
                        && current.getUsername().equals(principal.getUsername())
                        && current.getPassword().equals(principal.getPassword())
                        && current instanceof AccountUserDetails currentAccount
                        && currentAccount.getAccountId().equals(principal.getAccountId())
                        && java.util.Set.copyOf(current.getAuthorities()).equals(authentication.getAuthorities().stream()
                            .filter(authority -> !(authority instanceof org.springframework.security.core.authority.FactorGrantedAuthority))
                            .collect(java.util.stream.Collectors.toSet()));
            } catch (UsernameNotFoundException exception) {
                valid = false;
            }
            if (!valid) {
                SecurityContextHolder.clearContext();
                var session = request.getSession(false);
                if (session != null) session.invalidate();
                response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
                response.setContentType("application/json");
                response.setCharacterEncoding(java.nio.charset.StandardCharsets.UTF_8);
                response.getWriter().write("{\"code\":\"session-expired\",\"message\":\"Reconnectez-vous à la plateforme.\"}");
                return;
            }
        }
        chain.doFilter(request, response);
    }
}
