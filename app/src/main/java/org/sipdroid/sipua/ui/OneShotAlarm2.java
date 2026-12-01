package org.sipdroid.sipua.ui;

/*
 * Copyright (C) 2009 The Sipdroid Open Source Project
 * 
 * This file is part of Sipdroid (http://www.sipdroid.org)
 * 
 * Sipdroid is free software; you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation; either version 3 of the License, or
 * (at your option) any later version.
 * 
 * This source code is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 * 
 * You should have received a copy of the GNU General Public License
 * along with this source code; if not, write to the Free Software
 * Foundation, Inc., 59 Temple Place, Suite 330, Boston, MA  02111-1307  USA
 */

import org.sipdroid.sipua.SipdroidEngine;

import android.annotation.TargetApi;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.preference.PreferenceManager;
import org.sipdroid.sipua.DebugLog;

public class OneShotAlarm2 extends BroadcastReceiver {

    @TargetApi(26)
	@Override
	public void onReceive(Context context, Intent intent) {
    	if (!Sipdroid.release) DebugLog.i("SipUA:","alarm2");
		for (int i = 0; i < SipdroidEngine.LINES; i++)
			if (PreferenceManager.getDefaultSharedPreferences(context).getBoolean(Settings.PREF_WLAN+(i!=0?i:""), Settings.DEFAULT_WLAN) ||
	        		PreferenceManager.getDefaultSharedPreferences(context).getBoolean(Settings.PREF_3G+(i!=0?i:""), Settings.DEFAULT_3G) ||
	        		PreferenceManager.getDefaultSharedPreferences(context).getBoolean(Settings.PREF_VPN+(i!=0?i:""), Settings.DEFAULT_VPN) ||
	        		PreferenceManager.getDefaultSharedPreferences(context).getBoolean(Settings.PREF_4G+(i!=0?i:""), Settings.DEFAULT_4G)) {
				if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !Receiver.hideConnNotification(context)) {
			        context.startForegroundService(new Intent(context, RegisterService.class));
			    } else {
			    	try {
			    		context.startService(new Intent(context,RegisterService.class));
			    	} catch (Exception e) {
			    		// background start not allowed
			    	}
			    }
	        	return;
	        }
        context.stopService(new Intent(context,RegisterService.class));
    }
}
