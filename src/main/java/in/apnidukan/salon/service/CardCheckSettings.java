package in.apnidukan.salon.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * The settings of the check of own card pictures and words, apart from every other AI use of the app: its own switch, key,
 * models and limit a day. Prices are US dollars per million tokens.
 */
@Component
final class CardCheckSettings {

    /** More than any question here is: a photo of 1280 px, our question and its shape. */
    private static final long INPUT_MOST = 10_000;

    private final boolean on;
    private final String firstModel;
    private final String secondModel;
    private final BigDecimal usdPerDay;
    private final BigDecimal[] first;
    private final BigDecimal[] second;

    CardCheckSettings(@Value("${app.card-check.on:false}") boolean on,
                      @Value("${app.card-check.first-model:claude-haiku-5-5}") String firstModel,
                      @Value("${app.card-check.second-model:claude-sonnet-5-6}") String secondModel,
                      @Value("${app.card-check.usd-per-day:2}") BigDecimal usdPerDay,
                      @Value("${app.card-check.first-input-usd-per-mtok:0.10}") BigDecimal firstInput,
                      @Value("${app.card-check.first-output-usd-per-mtok:0.50}") BigDecimal firstOutput,
                      @Value("${app.card-check.second-input-usd-per-mtok:2}") BigDecimal secondInput,
                      @Value("${app.card-check.second-output-usd-per-mtok:10}") BigDecimal secondOutput) {
        if (usdPerDay.signum() < 0 || firstInput.signum() < 0 || firstOutput.signum() < 0 || secondInput.signum() < 0
                || secondOutput.signum() < 0) {
            throw new IllegalStateException("The card check's limit and prices (CARD_CHECK_...) can't be below 0");
        }
        this.on = on;
        this.firstModel = firstModel.strip();
        this.secondModel = secondModel.strip();
        this.usdPerDay = usdPerDay;
        this.first = new BigDecimal[] {firstInput, firstOutput};
        this.second = new BigDecimal[] {secondInput, secondOutput};
    }

    boolean on() {
        return on;
    }

    /** One model for both: every check is its answer. */
    boolean onlySecond() {
        return firstModel.equals(secondModel);
    }

    BigDecimal usdPerDay() {
        return usdPerDay;
    }

    long limitMicros() {
        return usdPerDay.movePointRight(6).setScale(0, RoundingMode.DOWN).longValueExact();
    }

    /** In millionths of a dollar: a price per million tokens is that per token. */
    long costMicros(boolean bigger, long inputTokens, long outputTokens) {
        BigDecimal[] price = bigger ? second : first;
        return price[0].multiply(BigDecimal.valueOf(inputTokens)).add(price[1].multiply(BigDecimal.valueOf(outputTokens)))
                .setScale(0, RoundingMode.UP).longValueExact();
    }

    long mostMicros(boolean bigger) {
        return costMicros(bigger, INPUT_MOST, AnthropicCardChecker.MAX_TOKENS);
    }
}
