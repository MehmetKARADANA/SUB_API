package com.karadana.ceptefit.web;


import com.google.api.core.ApiFuture;
import com.google.cloud.firestore.*;
import com.karadana.ceptefit.auth.AuthService;
import com.karadana.ceptefit.model.Docs;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.*;


@RestController
@RequestMapping("/api")
public class PurchaseController {
    private final Firestore db;
    private final AuthService auth;

    public PurchaseController(Firestore db, AuthService auth) {
        this.db = db; this.auth = auth;
    }

    // ----- Kullanıcı: başvuru oluştur -----
    public record SubmitReq(String planId, String note) {}

    @PostMapping("/purchases/submit")
    public ResponseEntity<?> submit(@RequestHeader(value="Authorization", required=false) String authz,
                                    @RequestBody SubmitReq body) throws Exception {
        var d = auth.requireUser(authz);
        if (body == null || body.planId() == null || body.planId().isBlank())
            throw new IllegalArgumentException("planId_required");

        // Plan mevcut ve aktif mi?
        var planSnap = db.collection("plans").document(body.planId()).get().get();
        if (!planSnap.exists()) return ResponseEntity.badRequest().body(Map.of("error","plan_not_found"));
        var plan = planSnap.toObject(Docs.PlanDoc.class);
        if (!Boolean.TRUE.equals(plan.isActive())) return ResponseEntity.badRequest().body(Map.of("error","plan_inactive"));

        // pending başvuru aç
        var now = System.currentTimeMillis();
        var doc = new HashMap<String,Object>();
        doc.put("userId", d.uid());
        doc.put("planId", body.planId());
        doc.put("status", "pending");
        doc.put("note", body.note());
        doc.put("createdAt", now);

        var ref = db.collection("purchases").document();
        ref.set(doc).get();
        return ResponseEntity.ok(Map.of("purchaseId", ref.getId(), "status","pending"));
    }

    // ----- Admin: listele -----
    @GetMapping("/admin/purchases")
    public ResponseEntity<?> list(@RequestHeader(value="Authorization", required=false) String authz,
                                  @RequestParam(defaultValue = "pending") String status) throws Exception {

        // 1) Kimlik doğrula (ID token -> uid, email vs.)
        var d = auth.requireUser(authz); // verifyIdToken sonucu

        // 2) Yetkiyi Firestore'dan kontrol et
        var userSnap = db.collection("users").document(d.uid()).get().get();
        if (!userSnap.exists()) {
            return ResponseEntity.status(403).body(Map.of("error", "forbidden", "reason", "user-doc-missing"));
        }
        var role = userSnap.getString("role");
        if (!"admin".equals(role)) {
            return ResponseEntity.status(403).body(Map.of("error", "forbidden", "reason", "role-not-admin"));
        }

        // 3) İş mantığı
        var q = db.collection("purchases")
                .whereEqualTo("status", status)
              //  .orderBy("createdAt", Query.Direction.DESCENDING)
                .limit(200);

        var snap = q.get().get();
        if (snap.isEmpty()) {
            return ResponseEntity.ok(Map.of("items", List.of()));
        }

        var list = new ArrayList<Map<String, Object>>();
        for (var doc : snap.getDocuments()) list.add(doc.getData());

        return ResponseEntity.ok(Map.of("items", list));
      /*  var d = auth.requireUser(authz);
        auth.requireRole(d, "admin");

        var q = db.collection("purchases").whereEqualTo("status", status).orderBy("createdAt", Query.Direction.DESCENDING).limit(200);
        var snap = q.get().get();
        var list = new ArrayList<Map<String,Object>>();
        for (var doc : snap.getDocuments()) list.add(doc.getData());
        return ResponseEntity.ok(Map.of("items", list));*/
    }

    // ----- Admin: onayla -----
    public record DecisionReq(String membershipIdReuse /* opsiyonel: mevcut üyeliği uzatma */, Integer overrideDays, Integer overrideEntries) {}

    @PostMapping("/admin/purchases/{id}/approve")
    public ResponseEntity<?> approve(@RequestHeader(value="Authorization", required=false) String authz,
                                     @PathVariable String id,
                                     @RequestBody(required = false) DecisionReq body) throws Exception {
        var d = auth.requireUser(authz);
        auth.requireRole(d, "admin");

        var purchaseRef = db.collection("purchases").document(id);
        var purchaseSnap = purchaseRef.get().get();
        if (!purchaseSnap.exists()) return ResponseEntity.badRequest().body(Map.of("error","purchase_not_found"));
        var purchase = purchaseSnap.getData();
        if (!"pending".equals(purchase.get("status"))) return ResponseEntity.status(409).body(Map.of("error","not_pending"));

        var planId = (String) purchase.get("planId");
        var userId = (String) purchase.get("userId");
        var planSnap = db.collection("plans").document(planId).get().get();
        if (!planSnap.exists()) return ResponseEntity.badRequest().body(Map.of("error","plan_not_found"));
        var plan = planSnap.toObject(Docs.PlanDoc.class);
        if (!Boolean.TRUE.equals(plan.isActive())) return ResponseEntity.badRequest().body(Map.of("error","plan_inactive"));

        // Transaction: purchase->approved + membership aç/güncelle
        var now = System.currentTimeMillis();
        ApiFuture<Void> fut = db.runTransaction(tx -> {
            var p = tx.get(purchaseRef).get();
            if (!p.exists()) throw new RuntimeException("purchase_missing");
            if (!"pending".equals(p.getString("status"))) throw new RuntimeException("not_pending");

            DocumentReference membershipRef;
            boolean reuse = body != null && body.membershipIdReuse() != null && !body.membershipIdReuse().isBlank();
            if (reuse) {
                membershipRef = db.collection("memberships").document(body.membershipIdReuse());
            } else {
                membershipRef = db.collection("memberships").document();
            }

            // validity / entries hesapla (override varsa kullan)
            int days = (body != null && body.overrideDays() != null) ? body.overrideDays() : (plan.validityDays() != null ? plan.validityDays() : 30);
            int entries = (body != null && body.overrideEntries() != null) ? body.overrideEntries() : (plan.entryCount() != null ? plan.entryCount() : 0);

            long periodStart = now;
            long periodEnd = now + (long)days * 24 * 60 * 60 * 1000;

            Map<String,Object> membershipDoc = new HashMap<>();
            membershipDoc.put("userId", userId);
            membershipDoc.put("planId", planId);
            membershipDoc.put("status", "active");
            membershipDoc.put("periodStart", periodStart);
            membershipDoc.put("periodEnd", periodEnd);
            membershipDoc.put("remainingEntries", entries);
            membershipDoc.put("lastCheckinByFacility", new HashMap<String,Object>());

            if (reuse) {
                // Mevcut üyeliği uzat/güncelle (basit: yeni dönem ve entry reset)
                tx.update(membershipRef, membershipDoc);
            } else {
                tx.set(membershipRef, membershipDoc);
            }

            // purchase -> approved
            tx.update(purchaseRef, Map.of(
                    "status", "approved",
                    "decidedAt", now,
                    "decidedBy", d.uid(),
                    "membershipId", membershipRef.getId()
            ));

            return null;
        });
        fut.get();

        return ResponseEntity.ok(Map.of("ok", true, "status","approved"));
    }

    // ----- Admin: reddet -----
    public record RejectReq(String reason) {}
    @PostMapping("/admin/purchases/{id}/reject")
    public ResponseEntity<?> reject(@RequestHeader(value="Authorization", required=false) String authz,
                                    @PathVariable String id, @RequestBody(required = false) RejectReq body) throws Exception {
        var d = auth.requireUser(authz);
        auth.requireRole(d, "admin");

        var purchaseRef = db.collection("purchases").document(id);
        var purchaseSnap = purchaseRef.get().get();
        if (!purchaseSnap.exists()) return ResponseEntity.badRequest().body(Map.of("error","purchase_not_found"));
        var purchase = purchaseSnap.getData();
        if (!"pending".equals(purchase.get("status"))) return ResponseEntity.status(409).body(Map.of("error","not_pending"));

        var now = System.currentTimeMillis();
        purchaseRef.update(Map.of(
                "status", "rejected",
                "decidedAt", now,
                "decidedBy", d.uid(),
                "reason", body == null ? null : body.reason()
        )).get();

        return ResponseEntity.ok(Map.of("ok", true, "status","rejected"));
    }
}

