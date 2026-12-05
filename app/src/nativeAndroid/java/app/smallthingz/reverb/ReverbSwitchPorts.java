package app.smallthingz.reverb;

import app.smallthingz.nativecomponents.reverb.SwitchBinding;

/** App resource namespace only; localized strings are read from the host at node creation. */
final class ReverbSwitchPorts {
    private static final SwitchBinding PORT = new SwitchBinding(
            R.string.switch_role, R.string.state_on, R.string.state_off);

    static SwitchBinding binding() { return PORT; }

    private ReverbSwitchPorts() {}
}
