package com.karadana.ceptefit.web;


import com.karadana.ceptefit.auth.AuthService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestControllerAdvice
public class GlobalExceptionHandler {
    @ExceptionHandler(AuthService.Unauthorized.class)
    public ResponseEntity<?> handle401(AuthService.Unauthorized ex){ return ResponseEntity.status(401).body(err(ex.getMessage())); }
    @ExceptionHandler(AuthService.Forbidden.class)
    public ResponseEntity<?> handle403(AuthService.Forbidden ex){ return ResponseEntity.status(403).body(err(ex.getMessage())); }
    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<?> handle400(IllegalArgumentException ex){ return ResponseEntity.badRequest().body(err(ex.getMessage())); }
    @ExceptionHandler(Exception.class)
    public ResponseEntity<?> handle500(Exception ex){ return ResponseEntity.status(500).body(err("server_error")); }
    private static java.util.Map<String,Object> err(String m){ return java.util.Map.of("error", m); }
}
