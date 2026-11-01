package musegadget.executor;

import musegadget.MuseGadgetException;

/** Marks a drop-in definition that must be skipped (Go: InvalidCommand). */
public class InvalidCommand extends MuseGadgetException {
    public InvalidCommand(String message) {
        super(message);
    }
}
