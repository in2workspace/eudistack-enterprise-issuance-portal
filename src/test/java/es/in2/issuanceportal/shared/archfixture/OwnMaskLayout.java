package es.in2.issuanceportal.shared.archfixture;

import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.LayoutBase;

/** Architecture test fixture: a log layout of the portal, outside the SDK's mask. */
public class OwnMaskLayout extends LayoutBase<ILoggingEvent> {

    @Override
    public String doLayout(ILoggingEvent event) {
        return event.getFormattedMessage();
    }
}
