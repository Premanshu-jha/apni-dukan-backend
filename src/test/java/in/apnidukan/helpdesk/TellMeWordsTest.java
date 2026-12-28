package in.apnidukan.helpdesk;

import in.apnidukan.helpdesk.domain.TellMeWords;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** What is kept of a "Tell me when one opens" once she was told. */
class TellMeWordsTest {

    private static final String OURS = "Please tell me when a salon opens near me.";

    @Test
    void onlyTheAppsOwnSentenceIsKept() {
        assertThat(TellMeWords.kept(OURS)).isEqualTo(OURS);
        assertThat(TellMeWords.kept("Flat 402. Please tell me  when a salon opens near me, Yapral")).isEqualTo(OURS);
        assertThat(TellMeWords.kept("నా దగ్గర్లో సెలూన్ వస్తే దయచేసి నాకు చెప్పండి.\nఫ్లాట్ 402")).isEqualTo("నా దగ్గర్లో సెలూన్ వస్తే దయచేసి నాకు చెప్పండి.");
        assertThat(TellMeWords.kept("Tell me when you come to flat 402")).isEqualTo("-");
        assertThat(TellMeWords.kept("-")).as("erased before").isEqualTo("-");
        assertThat(TellMeWords.kept("")).isEqualTo("-");
    }

    @Test
    void inOurEmailsOnlyWhatIsQuotedOfHersGoes() {
        assertThat(TellMeWords.keptInQuotes("Hi Asha,\n\nGood news.\n\nYou wrote:\n> " + OURS + "\n> \n> Flat 402\n\nClozest"))
                .isEqualTo("Hi Asha,\n\nGood news.\n\nYou wrote:\n> " + OURS + "\n\nClozest");
        assertThat(TellMeWords.keptInQuotes("You wrote:\n> Flat 402")).isEqualTo("You wrote:\n> -");
        assertThat(TellMeWords.keptInQuotes("Nothing of hers\n")).isEqualTo("Nothing of hers\n");
        String long_ = "> line\n".repeat(20_000);
        assertThat(TellMeWords.keptInQuotes(long_)).isEqualTo("> -\n");
    }
}
