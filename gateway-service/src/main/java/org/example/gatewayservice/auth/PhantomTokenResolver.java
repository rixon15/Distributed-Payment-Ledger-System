package org.example.gatewayservice.auth;

import lombok.RequiredArgsConstructor;
import org.example.gatewayservice.auth.exception.TokenResolutionException;
import org.example.grpc.auth.AuthServiceGrpc;
import org.example.grpc.auth.ResolvedToken;
import org.example.grpc.auth.TokenExchangeRequest;
import org.example.grpc.auth.TokenExchangeResponse;
import org.springframework.stereotype.Service;

import java.time.Instant;

@Service
@RequiredArgsConstructor
public class PhantomTokenResolver {

    private final TokenCacheService tokenCacheService;
    private final DpopProofValidator dpopProofValidator;
    private final DpopReplayGuard dpopReplayGuard;
    private final AuthServiceGrpc.AuthServiceBlockingStub authServiceBlockingStub;

    public InternalToken resolve(TokenResolutionRequest request) {
        CachedToken token = tokenCacheService.get(request.opaqueToken(), request.audience())
                .orElseGet(() -> exchangeAndCache(request));

        String jti = dpopProofValidator.validate(new DpopValidationRequest(
                request.dpopProof(), token.cnfJkt(), request.httpMethod(), request.httpUri(), request.opaqueToken()
        ));

        dpopReplayGuard.checkAndRecord(jti);

        return new InternalToken(request.audience(), token.accessToken());
    }

    private CachedToken exchangeAndCache(TokenResolutionRequest request) {
        TokenExchangeResponse response = authServiceBlockingStub.exchangeToken(TokenExchangeRequest.newBuilder()
                .setOpaqueToken(request.opaqueToken())
                .setDpopProof(request.dpopProof())
                .setResource(request.audience())
                .build());

        if(response.getResultCase() != TokenExchangeResponse.ResultCase.RESOLVED)
            throw new TokenResolutionException("Token exchange failed: " + response.getInvalid().getReason());

        ResolvedToken resolved = response.getResolved();
        CachedToken token = new CachedToken(
                resolved.getAccessToken(),
                resolved.getCnfJkt(),
                Instant.ofEpochSecond(resolved.getExpiresAt().getSeconds(), resolved.getExpiresAt().getNanos())
        );

        tokenCacheService.put(request.opaqueToken(), request.audience(), token);

        return token;
    }
}
