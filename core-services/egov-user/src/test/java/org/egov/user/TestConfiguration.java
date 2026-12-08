package org.egov.user;

import java.security.GeneralSecurityException;

import org.egov.user.security.AuthCryptoService;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.core.KafkaTemplate;

import static org.mockito.Mockito.mock;

@Configuration
public class TestConfiguration {

    @Bean
    @SuppressWarnings("unchecked")
    public KafkaTemplate<String, Object> kafkaTemplate() {
        return mock(KafkaTemplate.class);
    }

    // Needed by CredentialDecryptionAdvice, which @WebMvcTest loads with every controller. Plaintext passes through.
    @Bean
    public AuthCryptoService authCryptoService() throws GeneralSecurityException {
        return new AuthCryptoService("");
    }

}
