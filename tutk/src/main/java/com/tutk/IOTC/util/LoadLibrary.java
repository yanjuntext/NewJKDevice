package com.tutk.IOTC.util;


public class LoadLibrary {
    /* Please call the following api to set your log path, otherwise no log file will be generated:
       TUTK_Set_Log_Attr(),
       IOTC_Set_Log_Attr(),
       AV_Set_Log_Attr(),
       RDT_Set_Log_Attr(),
       P2PTunnel_Set_Log_Attr(),
       Nebula_Set_Log_Attr()
    */
    public static final boolean TRACE = false;
    public static final String TAG = "LoadLibrary";

    public static void load(String library) {
       System.loadLibrary(TRACE ? library + "T" : library);
    }
}

