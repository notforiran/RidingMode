package com.ridingmode.app;

import android.os.Bundle;
import android.speech.RecognitionListener;
import android.speech.SpeechRecognizer;
import java.util.ArrayList;

public class RiderRecognitionListener implements RecognitionListener {
    private final RidingForegroundService service;
    private final int generation;
    private final int sessionToken;

    public RiderRecognitionListener(RidingForegroundService service, int generation, int sessionToken) {
        this.service = service;
        this.generation = generation;
        this.sessionToken = sessionToken;
    }

    @Override public void onReadyForSpeech(Bundle params) { service.onRecognizerReady(generation, sessionToken); }
    @Override public void onBeginningOfSpeech() { service.onRecognizerSpeechStarted(generation, sessionToken); }
    @Override public void onRmsChanged(float rmsdB) { }
    @Override public void onBufferReceived(byte[] buffer) { }
    @Override public void onEndOfSpeech() { service.onRecognizerSpeechEnded(generation, sessionToken); }
    @Override public void onError(int error) { service.onRecognizerError(generation, sessionToken, error); }
    @Override public void onEvent(int eventType, Bundle params) { }
    @Override public void onPartialResults(Bundle partialResults) { }

    @Override
    public void onResults(Bundle results) {
        ArrayList<String> matches = null;
        if (results != null) {
            matches = results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
        }
        float[] confidenceScores = results == null
                ? null
                : results.getFloatArray(SpeechRecognizer.CONFIDENCE_SCORES);
        service.onRecognizerResults(generation, sessionToken, matches, confidenceScores);
    }
}
