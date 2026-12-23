package in.apnidukan.salon.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.net.URI;

/** The AI that looks at own card pictures and words, only when it has its own key (CARD_CHECK_AI_KEY). */
@Configuration(proxyBeanMethods = false)
class CardCheckerConfig {

    @Bean
    @ConditionalOnExpression("!'${app.card-check.ai-key:}'.isBlank()")
    CardChecker anthropicCardChecker(@Value("${app.card-check.ai-key}") String key,
                                     @Value("${app.card-check.first-model:claude-haiku-5-5}") String first,
                                     @Value("${app.card-check.first-effort:}") String firstEffort,
                                     @Value("${app.card-check.second-model:claude-sonnet-5-6}") String second,
                                     @Value("${app.card-check.second-effort:low}") String secondEffort,
                                     @Value("${app.card-check.ai-url:}") String url) {
        return new AnthropicCardChecker(key.strip(), new AnthropicCardChecker.Model(first.strip(), firstEffort.strip()),
                new AnthropicCardChecker.Model(second.strip(), secondEffort.strip()),
                url.isBlank() ? AnthropicCardChecker.ANTHROPIC : URI.create(url.strip()), AnthropicCardChecker.ANSWER_TIMEOUT);
    }
}
