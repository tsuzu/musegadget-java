package musegadget.voicecall;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import musegadget.MuseGadgetException;
import musegadget.wirejson.WireJson;

/**
 * Provider-audio fencing after local or server-side interruption.
 * Port of voice_gate.py in the reference muse-gadget-sdk.
 *
 * <p>CAVD provider IDs, not mapper response.created IDs, identify stale
 * PCM. A new caller's matching turn admits its reply and later
 * continuations. Output without lineage after a confirmed turn is
 * indistinguishable from that turn's continuation. Transcript text names
 * no provider response: it belongs to the latest response.created and
 * goes with the audio of the providers first heard since — it plays
 * while any of them plays, waits while one waits, and is dropped once
 * all of them are. Before that response has audio, words get the
 * verdict a new provider ID would. Each response.created starts a new
 * group, even if its ID repeats or is missing. Held words keep that
 * group when the next response.created arrives. A replacement drops
 * them only once their group has providers and all are stale. After an
 * interruption, words stay dropped until the next response.created.
 */
public final class ReplyGate {
    public static final int MAX_IDS = 128;

    // Provider states.
    static final int STALE = 0;
    static final int WAITING = 1;
    static final int PLAYING = 2;
    static final int CONTINUING = 3;

    // Verdicts for audio and words.
    public static final int DROP = 0;
    public static final int HOLD = 1;
    public static final int PLAY = 2;

    /** Provider response id -> state. */
    final Map<String, Integer> ids = new HashMap<>();
    private final Set<String> items = new HashSet<>();
    boolean fenced;
    /** The caller input item whose reply is being fenced, or null. */
    String item;
    boolean confirmed;
    boolean blocked;
    boolean turnFresh;
    private boolean flushPlaying;
    private boolean flushWaiting;
    /** The latest response.created id not yet done, or null. */
    String openResponse;
    private boolean wordsFenced;
    /** Providers first heard since the latest response.created. */
    List<String> wordsIds = new ArrayList<>();

    /** A valid identifier value, or null. */
    public static String identifier(Object value) {
        if (!(value instanceof String s) || s.isEmpty() || s.indexOf('\0') >= 0) {
            return null;
        }
        return s.getBytes(StandardCharsets.UTF_8).length <= 128 ? s : null;
    }

    /** The CAVD provider id of an audio delta event, or null. */
    public static String providerId(Map<String, Object> event) {
        if (!"continuous_audio_video.delta".equals(event.get("type"))) {
            return null;
        }
        return identifier(event.get("response_id"));
    }

    public void interrupt() {
        interrupt(null);
    }

    public void interrupt(String newItem) {
        fenced = true;
        wordsFenced = true;
        for (Map.Entry<String, Integer> e : ids.entrySet()) {
            e.setValue(STALE);
        }
        item = newItem;
        confirmed = false;
        blocked = false;
        turnFresh = false;
        openResponse = null;
        flushPlaying = true;
        flushWaiting = true;
    }

    private void replace(int[] states, int target) {
        for (Map.Entry<String, Integer> e : ids.entrySet()) {
            for (int state : states) {
                if (e.getValue() == state) {
                    e.setValue(target);
                    break;
                }
            }
        }
    }

    private boolean has(int... states) {
        for (int value : ids.values()) {
            for (int state : states) {
                if (value == state) {
                    return true;
                }
            }
        }
        return false;
    }

    public boolean waiting() {
        return has(WAITING);
    }

    public boolean playing() {
        return has(PLAYING, CONTINUING);
    }

    /** Whether a reply is held awaiting its caller turn's confirmation. */
    public boolean holding() {
        return fenced && item != null && !item.isEmpty() && !blocked && !confirmed;
    }

    /** Returns {flushPlaying, flushWaiting} and clears both flags. */
    public boolean[] takeFlush() {
        boolean[] flags = {flushPlaying, flushWaiting};
        flushPlaying = false;
        flushWaiting = false;
        return flags;
    }

    /** Feeds one server event into the gate. */
    public void event(Map<String, Object> event) {
        Object kindValue = event.get("type");
        String kind = kindValue instanceof String s ? s : "";
        switch (kind) {
            case "input_audio_buffer.speech_started" -> {
                String itemId = identifier(event.get("item_id"));
                if (itemId != null) {
                    if (items.contains(itemId)) {
                        return; // A delayed/repeated speech start cannot select an older caller.
                    }
                    if (items.size() == MAX_IDS) {
                        throw new MuseGadgetException("too many caller input identities");
                    }
                    items.add(itemId);
                }
                interrupt(itemId);
            }
            case "hatch.voice.turn_started" -> {
                String itemId = identifier(event.get("item_id"));
                if (item == null || item.isEmpty() || itemId == null
                        || identifier(event.get("submission_message_id")) == null) {
                    return;
                }
                if (!itemId.equals(item)) {
                    flushWaiting |= waiting();
                    flushPlaying |= has(CONTINUING);
                    replace(new int[]{WAITING, CONTINUING}, STALE);
                    blocked = true;
                    turnFresh = false;
                    return;
                }
                boolean hadReply = waiting() || playing();
                replace(new int[]{WAITING, CONTINUING}, PLAYING);
                confirmed = true;
                blocked = false;
                turnFresh = !hadReply;
            }
            case "hatch.voice.input_suppressed" -> {
                if (item != null && item.equals(identifier(event.get("item_id")))) {
                    interrupt();
                }
            }
            case "response.created", "response.done", "response.completed" -> {
                if (kind.equals("response.created")) {
                    wordsFenced = false;
                    wordsIds = new ArrayList<>();
                }
                Map<String, Object> response = WireJson.asMap(event.get("response"));
                String responseId = response != null ? identifier(response.get("id")) : null;
                if (responseId != null) {
                    if (kind.equals("response.created")) {
                        openResponse = responseId;
                    } else if (responseId.equals(openResponse)) {
                        openResponse = null;
                    }
                }
            }
            default -> {
            }
        }
    }

    /** The verdict for transcript words of the latest response. */
    public int words() {
        if (wordsFenced) {
            return DROP;
        }
        if (!wordsIds.isEmpty()) {
            // Words go with the response's own audio. A dropped provider
            // first heard in it too, such as a late foreign turn's reply,
            // doesn't silence one still playing.
            boolean anyWaiting = false;
            for (String responseId : wordsIds) {
                Integer state = ids.get(responseId);
                if (state != null && (state == PLAYING || state == CONTINUING)) {
                    return PLAY;
                }
                if (state != null && state == WAITING) {
                    anyWaiting = true;
                }
            }
            return anyWaiting ? HOLD : DROP;
        }
        if (fenced && (item == null || item.isEmpty() || blocked)) {
            return DROP;
        }
        return holding() ? HOLD : PLAY;
    }

    /** The verdict for one audio delta event. */
    public int audio(Map<String, Object> event) {
        String responseId = providerId(event);
        if (responseId == null) {
            return fenced ? DROP : PLAY;
        }
        Integer known = ids.get(responseId);
        if (known != null) {
            return known == WAITING ? HOLD : known == STALE ? DROP : PLAY;
        }
        if (ids.size() == MAX_IDS) {
            throw new MuseGadgetException("too many provider response identities");
        }
        int state;
        if (!fenced) {
            state = PLAYING;
        } else if (item == null || item.isEmpty() || blocked) {
            state = STALE;
        } else if (confirmed) {
            flushPlaying |= playing();
            replace(new int[]{PLAYING, CONTINUING}, STALE);
            state = turnFresh ? PLAYING : CONTINUING;
            turnFresh = false;
        } else {
            flushWaiting |= waiting();
            replace(new int[]{WAITING}, STALE);
            state = WAITING;
        }
        ids.put(responseId, state);
        wordsIds.add(responseId);
        return state == WAITING ? HOLD : state == STALE ? DROP : PLAY;
    }
}
