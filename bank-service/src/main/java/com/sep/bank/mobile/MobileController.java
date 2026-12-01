package com.sep.bank.mobile;

import java.util.List;
import java.util.UUID;

import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.sep.bank.common.exception.ApiException;
import com.sep.bank.mobile.MobileDtos.IpsPreview;
import com.sep.bank.mobile.MobileDtos.IpsRequest;
import com.sep.bank.mobile.MobileDtos.IpsResult;
import com.sep.bank.mobile.MobileDtos.LoginRequest;
import com.sep.bank.mobile.MobileDtos.LoginResponse;
import com.sep.bank.mobile.MobileDtos.Profile;
import com.sep.bank.mobile.MobileDtos.TransactionView;
import com.sep.bank.payment.IpsPaymentService;

import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;

/**
 * API mobilne aplikacije banke kupca. Osim prijave, svi endpointi zahtevaju {@code Authorization: Bearer}
 * token (MobileAuthFilter), a račun sa kog se plaća je uvek račun prijavljenog korisnika.
 */
@RestController
@RequestMapping("/mobile")
@RequiredArgsConstructor
public class MobileController {

    private final MobileAuthService authService;
    private final MobileAccountService accountService;
    private final IpsPaymentService ipsService;

    @PostMapping("/auth/login")
    public LoginResponse login(@RequestBody LoginRequest request, HttpServletRequest http) {
        if (request == null) {
            throw ApiException.badRequest("MALFORMED_REQUEST", "Neispravan zahtev");
        }
        return authService.login(request.username(), request.password(), http.getRemoteAddr());
    }

    @PostMapping("/auth/logout")
    public ResponseEntity<Void> logout(HttpServletRequest http) {
        authService.logout(MobileAuthFilter.bearer(http));
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/me")
    public Profile me(@AuthenticationPrincipal UUID customerId) {
        return accountService.profile(customerId);
    }

    @GetMapping("/transactions")
    public List<TransactionView> transactions(@AuthenticationPrincipal UUID customerId) {
        return accountService.transactions(customerId);
    }

    /** Provera skeniranog koda pre potvrde plaćanja. */
    @PostMapping("/ips/preview")
    public IpsPreview preview(@AuthenticationPrincipal UUID customerId, @RequestBody IpsRequest request) {
        return ipsService.preview(payload(request));
    }

    /** Plaćanje skeniranog koda sa računa prijavljenog korisnika. */
    @PostMapping("/ips/pay")
    public IpsResult pay(@AuthenticationPrincipal UUID customerId, @RequestBody IpsRequest request) {
        return ipsService.pay(customerId, payload(request), request.accountNumber());
    }

    private static String payload(IpsRequest request) {
        if (request == null || request.payload() == null || request.payload().isBlank()) {
            throw ApiException.badRequest("INVALID_QR", "QR kod je prazan.");
        }
        return request.payload();
    }
}
