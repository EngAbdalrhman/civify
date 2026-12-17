package com.app.civify.controller.general;

import com.app.civify.dto.auth.AuthRequest;
import com.app.civify.dto.auth.AuthResponse;
import com.app.civify.dto.auth.PermissionsResponse;
import com.app.civify.service.auth.AuthService;
import com.app.civify.service.auth.EmailVerificationService;
import com.app.civify.service.auth.ExtensionOAuthCodeService;
import com.app.civify.service.auth.ExtensionOAuthService;
import com.app.civify.service.auth.PasswordRecoveryService;
import com.app.civify.util.CommonResponse;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;

import org.springframework.beans.factory.annotation.Value;
import com.app.civify.util.JwtConstants;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.util.Map;

import lombok.extern.slf4j.Slf4j;

/**
 * Auth controller with complete flows: - Registration with email verification -
 * Login with optional 2FA - OAuth2 integration - Token refresh and logout
 */
@RestController
@RequestMapping("/auth")
@RequiredArgsConstructor
@Slf4j
public class AuthController {

    private final AuthService authService;
    private final EmailVerificationService emailVerificationService;
    private final PasswordRecoveryService passwordRecoveryService;
    private final ExtensionOAuthCodeService extensionOAuthCodeService;
    private final ExtensionOAuthService extensionOAuthService;

    @Value("${refresh.token.secure}")
    private boolean secureToken;

    @Value("${app.frontend.base-url}")
    private String frontendUrl;
    /**
     * Register new user - sends verification email
     */
    @PostMapping("/register")
    public ResponseEntity<AuthResponse> register(@RequestBody AuthRequest request) {
        log.info("Processing user registration request for email: {}", request.getEmail());
        AuthResponse response = authService.register(request);
        log.info("User registration completed successfully for email: {}", request.getEmail());
        return ResponseEntity.ok(response);
    }

    /**
     * REST login endpoint - returns tokens in response body (no cookies).
     * Designed for clients that can't use cookies (e.g. Chrome extensions).
     */
    @PostMapping("/login")
    public ResponseEntity<AuthResponse> login(@RequestBody AuthRequest request) {
        log.info("Processing REST login request");
        AuthResponse response = authService.login(request);
        return ResponseEntity.ok(response);
    }

    @GetMapping("/oauth2/authorization/{provider}")
    public void startExtensionOAuth(
            @PathVariable String provider,
            @RequestParam("redirectUri") String redirectUri,
            HttpServletRequest request,
            HttpServletResponse response) throws IOException {
        String target = extensionOAuthService.buildSpringAuthorizationRedirectUrl(
                provider,
                redirectUri,
                request.getContextPath()
        );
        response.sendRedirect(target);
    }

    @PostMapping("/oauth/exchange-code")
    public ResponseEntity<Map<String, String>> exchangeExtensionCode(@RequestBody Map<String, String> request) {
        String code = request.get("code");
        if (code == null || code.isBlank()) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(Map.of("error", "missing_code"));
        }
        String accessToken = extensionOAuthCodeService.consumeCode(code);
        if (accessToken == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("error", "invalid_or_expired_code"));
        }
        return ResponseEntity.ok(Map.of("accessToken", accessToken));
    }

    /**
     * Verify email with token from email link
     * Redirects to frontend callback page after verification
     */
    @GetMapping("/verify-email")
    public void verifyEmail(@RequestParam("token") String token, HttpServletResponse response) throws IOException {
        boolean verified = emailVerificationService.verifyEmail(token);

        if (verified) {
            // Redirect to frontend with success status
            String redirectUrl = frontendUrl + "/auth/callback?verified=true";
            response.sendRedirect(redirectUrl);
            log.info("Email verified successfully, redirecting to frontend");
        } else {
            // Redirect to frontend with error status
            String redirectUrl = frontendUrl + "/auth/callback?verified=false&error=invalid_token";
            response.sendRedirect(redirectUrl);
            log.error("Email verification failed - invalid or expired token");
        }
    }

    /**
     * Resend verification email
     */
    @PostMapping("/resend-verification")
    public ResponseEntity<CommonResponse> resendVerification(@RequestParam("email") String email) {
        log.info("Processing resend verification email request for email: {}", email);
        emailVerificationService.resendVerificationEmail(email);
        log.info("Verification email resent successfully for email: {}", email);
        return ResponseEntity.ok(CommonResponse.success(
                "Verification email sent! Please check your inbox.",
                null
        ));
    }

    /**
     * Verify 2FA OTP
     */
    @PostMapping("/verify-otp")
    public ResponseEntity<AuthResponse> verify2FA(
            @RequestParam("username") String username,
            @RequestParam("code") String code) {
        AuthResponse auth = authService.verifyOtp(username, code);
        // Browser sessions renew through the httpOnly cookie, as after password login.
        // Without it a 2FA session ended when the 15-minute access token expired.
        if (auth != null && auth.getRefreshToken() != null) {
            ResponseCookie refreshCookie = ResponseCookie.from(JwtConstants.REFRESH_TOKEN_COOKIE_NAME, auth.getRefreshToken())
                    .httpOnly(true)
                    .secure(secureToken)
                    .path(JwtConstants.TOKEN_COOKIE_PATH)
                    .maxAge(JwtConstants.REFRESH_TOKEN_COOKIE_MAX_AGE)
                    .sameSite("None")
                    .build();
            return ResponseEntity.ok().header(HttpHeaders.SET_COOKIE, refreshCookie.toString()).body(auth);
        }
        return ResponseEntity.ok(auth);
    }


    /**
     * Logout - blacklists access token and revokes refresh token
     */
    @PostMapping("/logout")
    public ResponseEntity<CommonResponse> logout(
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @RequestParam("refreshToken") String refreshToken) {

        // Extract access token from Authorization header
        String accessToken = null;
        if (authHeader != null && authHeader.startsWith("Bearer ")) {
            accessToken = authHeader.substring(7);
        }

        authService.logout(accessToken, refreshToken);
        return ResponseEntity.ok(CommonResponse.success("Logged out successfully", null));
    }

    /**
     * Enable 2FA for user
     */
    @PostMapping("/enable-2fa")
    public ResponseEntity<CommonResponse> enable2FA(@RequestParam("username") String username) {
        authService.enable2fa(username);
        return ResponseEntity.ok(CommonResponse.success("2FA enabled successfully", null));
    }

    /**
     * Disable 2FA for user
     */
    @PostMapping("/disable-2fa")
    public ResponseEntity<CommonResponse> disable2FA(@RequestParam("username") String username) {
        authService.disable2fa(username);
        return ResponseEntity.ok(CommonResponse.success("2FA disabled successfully", null));
    }

    /**
     * Get user permissions (encrypted and plain)
     * Requires valid JWT in Authorization header
     */
    @GetMapping("/permissions")
    public ResponseEntity<PermissionsResponse> getUserPermissions(
            @RequestHeader(value = "Authorization", required = false) String authHeader) {
        
        // Extract token from "Bearer <token>" header
        if (authHeader == null || !authHeader.startsWith("Bearer ")) {
            return ResponseEntity.status(401).build();
        }
        
        String token = authHeader.substring(7);
        PermissionsResponse response = passwordRecoveryService.getUserPermissions(token);
        
        log.info("Permissions retrieved for user from token");
        return ResponseEntity.ok(response);
    }

    /**
     * Initiate password reset - sends OTP to user's email
     * Accepts either email or username
     */
    @PostMapping("/forgot-password")
    public ResponseEntity<CommonResponse> forgotPassword(
            @RequestParam(required = false) String email,
            @RequestParam(required = false) String username) {
        
        log.info("Processing forgot password request");
        passwordRecoveryService.initiatePasswordReset(email, username);
        
        return ResponseEntity.ok(CommonResponse.success(
                "If an account exists with this email/username, you will receive a password reset OTP shortly.",
                null
        ));
    }

    /**
     * Step 1: Verify OTP for password reset
     * Returns a temporary reset token valid for 5 minutes
     */
    @PostMapping("/verify-reset-otp")
    public ResponseEntity<CommonResponse> verifyResetOtp(
            @RequestParam(required = false) String email,
            @RequestParam(required = false) String username,
            @RequestParam String otp) {
        
        log.info("Processing OTP verification for password reset");
        String resetToken = passwordRecoveryService.verifyOtpForPasswordReset(email, username, otp);
        
        return ResponseEntity.ok(CommonResponse.success(
                "OTP verified successfully. You may now reset your password.",
                Map.of("resetToken", resetToken)
        ));
    }

    /**
     * Step 2: Reset password using temporary reset token
     * The reset token is obtained from step 1 (verify OTP)
     */
    @PostMapping("/reset-password")
    public ResponseEntity<CommonResponse> resetPassword(
            @RequestParam String resetToken,
            @RequestParam String newPassword) {
        
        log.info("Processing password reset with token");
        passwordRecoveryService.resetPasswordWithToken(resetToken, newPassword);
        
        return ResponseEntity.ok(CommonResponse.success(
                "Password reset successful! Please login with your new password.",
                null
        ));
    }

    /**
     * Change password for authenticated user
     * Requires current password verification before updating
     */
    @PostMapping("/change-password")
    public ResponseEntity<CommonResponse> changePassword(
            @RequestBody com.app.civify.dto.auth.ChangePasswordRequest request) {
        
        log.info("Processing password change request");
        authService.changePassword(request);
        
        return ResponseEntity.ok(CommonResponse.success(
                "Password changed successfully!",
                null
        ));
    }

}
