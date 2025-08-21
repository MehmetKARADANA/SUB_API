package com.karadana.ceptefit.auth;

import com.google.firebase.auth.FirebaseAuth;
import com.google.firebase.auth.FirebaseToken;
import org.springframework.stereotype.Service;

import java.util.Map;

@Service
public class AuthService {

    public Decoded requireUser(String authorizationHeader) {
        if (authorizationHeader == null || !authorizationHeader.startsWith("Bearer "))
            throw new Unauthorized("missing_token");
        var token = authorizationHeader.substring(7);
        try {
            FirebaseToken decoded = FirebaseAuth.getInstance().verifyIdToken(token);
            String uid = decoded.getUid();
            Map<String,Object> claims = decoded.getClaims();
            String role = claims.getOrDefault("role","user").toString();
            String facilityId = claims.getOrDefault("facilityId", "").toString();
            return new Decoded(uid, role, facilityId);
        } catch (Exception e) {
            throw new Unauthorized("invalid_token");
        }
    }

    public void requireRole(Decoded d, String... allowed) {
        for (String a : allowed) if (a.equalsIgnoreCase(d.role())) return;
        throw new Forbidden("forbidden");
    }

    public record Decoded(String uid, String role, String facilityId) {}

    public static class Unauthorized extends RuntimeException { public Unauthorized(String m){super(m);} }
    public static class Forbidden extends RuntimeException { public Forbidden(String m){super(m);} }
}
