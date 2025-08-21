package com.karadana.ceptefit.model;

import java.util.List;


public class Docs {
    public record PlanDoc(Integer entryCount, Integer validityDays, List<String> facilityTypes, Boolean isActive) {}
    public record FacilityDoc(String status, String facilityType) {}
    public static String periodKeyNow() {
        var d = java.time.OffsetDateTime.now(java.time.ZoneOffset.UTC);
        return d.getYear()+"-"+String.format("%02d", d.getMonthValue());
    }
}

