package com.karadana.ceptefit.web;


import com.google.api.core.ApiFuture;
import com.google.cloud.firestore.*;
import com.karadana.ceptefit.auth.AuthService;
import com.karadana.ceptefit.model.Docs;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import java.util.*;

import static com.karadana.ceptefit.model.Docs.periodKeyNow;

@RestController
@RequestMapping("/api")
public class ApiController {
    private final Firestore db;
    private final AuthService auth;

    public ApiController(Firestore db, AuthService auth) {
        this.db = db; this.auth = auth;
    }

    @GetMapping("/subscriptions/me")
    public ResponseEntity<?> me(@RequestHeader(value="Authorization", required=false) String authz) throws Exception {
        var d = auth.requireUser(authz);
        var q = db.collection("memberships")
                .whereEqualTo("userId", d.uid())
                .whereEqualTo("status", "active").limit(1);
        var snap = q.get().get();
        if (snap.isEmpty()) return ResponseEntity.status(404).body(Map.of("error","no_active_membership"));
        return ResponseEntity.ok(snap.getDocuments().get(0).getData());
    }

    public record IssueReq(String facilityId) {}
    @PostMapping("/checkins/issue-token")
    public ResponseEntity<?> issue(@RequestHeader(value="Authorization", required=false) String authz,
                                   @RequestBody IssueReq body) throws Exception {
        if (body == null || body.facilityId() == null || body.facilityId().isBlank())
            throw new IllegalArgumentException("facilityId_required");
        var d = auth.requireUser(authz);

        // aktif membership
        var mQ = db.collection("memberships")
                .whereEqualTo("userId", d.uid()).whereEqualTo("status","active").limit(1);
        var mSnap = mQ.get().get();
        if (mSnap.isEmpty()) return ResponseEntity.badRequest().body(Map.of("error","no_active_membership"));
        var mRef = mSnap.getDocuments().get(0).getReference();
        var m = mSnap.getDocuments().get(0);

        // plan & facility
        var planId = m.getString("planId");
        var planSnap = db.collection("plans").document(planId).get().get();
        if (!planSnap.exists()) return ResponseEntity.badRequest().body(Map.of("error","plan_not_found"));
        var plan = planSnap.toObject(Docs.PlanDoc.class);
        var facSnap = db.collection("facilities").document(body.facilityId()).get().get();
        if (!facSnap.exists()) return ResponseEntity.badRequest().body(Map.of("error","facility_not_found"));
        var fac = facSnap.toObject(Docs.FacilityDoc.class);

        if (!Boolean.TRUE.equals(plan.isActive())) return ResponseEntity.badRequest().body(Map.of("error","plan_inactive"));
        if (!"approved".equalsIgnoreCase(fac.status())) return ResponseEntity.badRequest().body(Map.of("error","facility_inactive"));

        long now = System.currentTimeMillis();
        long periodEnd = m.getLong("periodEnd");
        int remaining = ((Number)m.get("remainingEntries")).intValue();
        if (now > periodEnd) return ResponseEntity.badRequest().body(Map.of("error","membership_expired"));
        if (remaining <= 0) return ResponseEntity.badRequest().body(Map.of("error","no_remaining_entries"));

        String facType = fac.facilityType() == null ? "A" : fac.facilityType();
        if (plan.facilityTypes() == null || !plan.facilityTypes().contains(facType))
            return ResponseEntity.status(403).body(Map.of("error","facility_type_not_allowed:"+facType));

        // tek kullanımlık kod
        String code = java.util.UUID.randomUUID().toString();
        long expireAt = now + 60_000;
        var pend = Map.of(
                "userId", d.uid(),
                "membershipId", mRef.getId(),
                "facilityId", body.facilityId(),
                "expireAt", expireAt,
                "used", false,
                "createdAt", now,
                "periodKey", periodKeyNow()
        );
        db.collection("pendingCheckins").document(code).set(pend).get();
        return ResponseEntity.ok(Map.of("code", code, "expiresIn", 60));
    }

    public record VerifyReq(String code) {}
    @PostMapping("/checkins/verify")
    public ResponseEntity<?> verify(@RequestHeader(value="Authorization", required=false) String authz,
                                    @RequestBody VerifyReq body) throws Exception {
        var d = auth.requireUser(authz);
        // rol kontrolü (tesis/admin)
        auth.requireRole(d, "facility_owner", "admin");

        if (body == null || body.code() == null || body.code().isBlank())
            throw new IllegalArgumentException("code_required");

        var pendRef = db.collection("pendingCheckins").document(body.code());
        var pendSnap = pendRef.get().get();
        if (!pendSnap.exists()) return ResponseEntity.badRequest().body(Map.of("error","invalid_code"));

        var pend = pendSnap.getData();
        if (Boolean.TRUE.equals(pend.get("used"))) return ResponseEntity.status(409).body(Map.of("error","already_used"));
        long now = System.currentTimeMillis();
        long expireAt = ((Number) pend.get("expireAt")).longValue();
        if (expireAt < now) return ResponseEntity.status(410).body(Map.of("error","expired"));

        String membershipId = (String) pend.get("membershipId");
        String facilityId = (String) pend.get("facilityId");
        var mbrRef = db.collection("memberships").document(membershipId);
        var adminStatsRef = db.collection("adminStats").document(periodKeyNow());
        var checkinRef = db.collection("checkins").document();

        // Transaction: hak düşür + checkin + admin sayaç + pending used
        ApiFuture<Void> fut = db.runTransaction(tx -> {
            var mDoc = tx.get(mbrRef).get();
            if (!mDoc.exists()) throw new RuntimeException("membership_missing");
            if (!"active".equals(mDoc.getString("status"))) throw new RuntimeException("not_active");
            int remaining = ((Number)mDoc.get("remainingEntries")).intValue();
            if (remaining <= 0) throw new RuntimeException("no_entries");

            // kalan hak -1 + lastCheckinByFacility güncelle
            Map<String,Object> lastBy = mDoc.contains("lastCheckinByFacility")
                    ? (Map<String,Object>) mDoc.get("lastCheckinByFacility") : new HashMap<>();
            lastBy.put(facilityId, now);
            tx.update(mbrRef, Map.of("remainingEntries", remaining-1, "lastCheckinByFacility", lastBy));

            // checkin kaydı
            tx.set(checkinRef, Map.of(
                    "userId", mDoc.getString("userId"),
                    "membershipId", membershipId,
                    "facilityId", facilityId,
                    "ts", now
            ));

            // admin stats
            var statsSnap = tx.get(adminStatsRef).get();
            Map<String,Object> write = new HashMap<>();
            if (statsSnap.exists()) {
                var cur = new HashMap<>(statsSnap.getData());
                int total = ((Number)cur.getOrDefault("total",0)).intValue() + 1;
                Map<String,Object> by = (Map<String,Object>) cur.getOrDefault("byFacility", new HashMap<>());
                by.put(facilityId, ((Number)by.getOrDefault(facilityId,0)).intValue()+1);
                write.put("total", total);
                write.put("byFacility", by);
            } else {
                write.put("total", 1);
                write.put("byFacility", Map.of(facilityId, 1));
            }
            write.put("periodKey", periodKeyNow());
            write.put("updatedAt", now);
            tx.set(adminStatsRef, write, SetOptions.merge());

            // pending'i kullanılmış işaretle
            tx.update(pendRef, Map.of("used", true, "usedAt", now));
            return null;
        });
        fut.get();

        return ResponseEntity.ok(Map.of("ok", true));
    }
}

