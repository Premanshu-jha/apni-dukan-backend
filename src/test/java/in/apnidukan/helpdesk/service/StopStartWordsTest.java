package in.apnidukan.helpdesk.service;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Deepak 9/10: START is understood in the same six languages as STOP (the words checked by Lakshmi). */
class StopStartWordsTest {

    @Test
    void startWorksInTheSameSixLanguagesAsStop() {
        // English, Hindi, Telugu, Marathi, Tamil, Kannada: one START word each, as typed (a full stop after it too)
        for (String start : List.of("START", "Start.", "शुरू करें", "शुरू।", "ప్రారంభించండి", "सुरू करा!",
                "தொடங்கு", "ಪ್ರಾರಂಭಿಸಿ",
                "चालू करो", "మొదలుపెట్టండి", "चालू करा", "ஆரம்பி", "ಶುರು ಮಾಡಿ", "स्टार्ट")) {
            assertThat(TicketService.isStart(start)).as(start).isTrue();
            assertThat(TicketService.isStop(start)).as(start).isFalse();
        }
        for (String stop : List.of("STOP", "रोकें", "ఆపు", "थांबवा", "நிறுத்து", "ನಿಲ್ಲಿಸಿ",
                "स्टॉप", "స్టాప్.", "ஸ்டாப்", "ಸ್ಟಾಪ್")) {
            assertThat(TicketService.isStop(stop)).as(stop).isTrue();
            assertThat(TicketService.isStart(stop)).as(stop).isFalse();
        }
        // Only the whole message: a sentence with the word in it is a support question
        for (String other : List.of("please start my booking", "शुरू कब होगा", "restart", "")) {
            assertThat(TicketService.isStart(other)).as(other).isFalse();
        }
        assertThat(TicketService.isStart(null)).isFalse();
    }
}
