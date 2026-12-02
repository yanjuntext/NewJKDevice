package com.tutk.IOTC;

import androidx.annotation.Keep;

@Keep
public class St_IOTCConnectInput{
    public int        authenticationType;
    public String     authKey; //only allow '0'~'9' & 'A'~'Z' & 'a'~'z'
    public String     deviceRegion;
    public int        timeout;
    public byte       dataTransmitMode; // 0:Adaptaion mode, 1:Integrity mode, 2:Compatibility mode
    public byte       lanModeDisable;
    public byte       p2pModeDisable;
}