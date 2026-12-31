package org.example.gatewayservice.core.openapi;

import io.swagger.v3.oas.annotations.OpenAPIDefinition;
import io.swagger.v3.oas.annotations.enums.SecuritySchemeIn;
import io.swagger.v3.oas.annotations.enums.SecuritySchemeType;
import io.swagger.v3.oas.annotations.info.Info;
import io.swagger.v3.oas.annotations.security.SecurityScheme;
import io.swagger.v3.oas.annotations.servers.Server;
import org.springframework.context.annotation.Configuration;

/** The parts of {@code openapi.yaml} that belong to no single endpoint. Has no effect at runtime. */
@Configuration
@OpenAPIDefinition(
        info = @Info(title = "Payment gateway", version = "v1", description = """
                Balances, transfers, deposits and withdrawals of the signed-in user. The user always comes from the \
                access token, never from the request.

                Errors are RFC 9457 problem details. Request bodies are read strictly: unknown fields, repeated \
                fields and amounts sent as numbers are refused."""),
        servers = @Server(url = "http://localhost:8080", description = "Local"))
@SecurityScheme(name = ApiDescription.TOKEN, type = SecuritySchemeType.HTTP, scheme = "DPoP",
        description = "Access token from authorization-service, sent as `Authorization: DPoP <token>`. `Bearer` is refused.")
@SecurityScheme(name = ApiDescription.PROOF, type = SecuritySchemeType.APIKEY, in = SecuritySchemeIn.HEADER,
        paramName = "DPoP", description = "A new RFC 9449 proof for every request, signed with ES256 or PS256 by the "
        + "key the token is bound to.")
public class ApiDescription {

    public static final String TOKEN = "accessToken";
    public static final String PROOF = "dpopProof";
}
