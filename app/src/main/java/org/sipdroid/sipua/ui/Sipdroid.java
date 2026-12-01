/*
 * Copyright (C) 2009 The Sipdroid Open Source Project
 * Copyright (C) 2008 Hughes Systique Corporation, USA (http://www.hsc.com)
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

package org.sipdroid.sipua.ui;

import java.lang.reflect.Array;
import java.util.ArrayList;
import java.util.List;
import org.sipdroid.sipua.R;
import org.sipdroid.sipua.SipdroidEngine;
import org.sipdroid.sipua.UserAgent;
import org.zoolu.tools.Random;
import android.Manifest;
import android.annotation.TargetApi;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.ContentResolver;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.DialogInterface.OnDismissListener;
import android.content.SharedPreferences;
import android.content.SharedPreferences.Editor;
import android.content.pm.PackageManager;
import android.content.pm.PackageManager.NameNotFoundException;
import android.database.Cursor;
import android.database.CursorWrapper;
import android.graphics.PorterDuff;
import android.graphics.drawable.Drawable;
import android.media.AudioManager;
import android.media.ToneGenerator;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.preference.PreferenceManager;
import android.provider.CallLog.Calls;
import android.text.Editable;
import android.text.TextWatcher;
import android.text.format.DateUtils;
import android.util.TypedValue;
import android.view.HapticFeedbackConstants;
import android.view.KeyEvent;
import android.view.LayoutInflater;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.View.OnKeyListener;
import android.view.inputmethod.InputMethodManager;
import android.widget.AdapterView;
import android.widget.AutoCompleteTextView;
import android.widget.BaseAdapter;
import android.widget.CursorAdapter;
import android.widget.Filterable;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.AdapterView.OnItemClickListener;
import android.widget.AdapterView.OnItemLongClickListener;

/////////////////////////////////////////////////////////////////////
// this the main activity of Sipdroid
// for modifying it additional terms according to section 7, GPL apply
// see ADDITIONAL_TERMS.txt
/////////////////////////////////////////////////////////////////////
public class Sipdroid extends Activity implements OnDismissListener {

	public static final boolean release = true;
	public static final boolean market = false;

	/* Following the menu item constants which will be used for menu creation */
	public static final int FIRST_MENU_ID = Menu.FIRST;
	public static final int CONFIGURE_MENU_ITEM = FIRST_MENU_ID + 1;
	public static final int ABOUT_MENU_ITEM = FIRST_MENU_ID + 2;
	public static final int EXIT_MENU_ITEM = FIRST_MENU_ID + 3;

	private static AlertDialog m_AlertDlg;
	AutoCompleteTextView sip_uri_box,sip_uri_box2;
	View callButton;
	AlertDialog permd;
	ImageView statusDot;
	View statusPill;
	TextView statusText;
	View recentsPanel, keypadPanel;
	View recentsTabPill, keypadTabPill;
	ImageView recentsTabIcon, keypadTabIcon;
	TextView recentsTabLabel, keypadTabLabel;
	ImageButton sipModeButton;
	View keyDelButton;
	ToneGenerator keypadToneGen;
	final Handler statusHandler = new Handler();
	final Runnable statusUpdater = new Runnable() {
		public void run() {
			updateStatusDot();
			statusHandler.postDelayed(this, 2000);
		}
	};
	
	@TargetApi(23)
	@Override
	public void onStart() {
		super.onStart();
		Receiver.engine(this).registerMore();
		
    	if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
			final String[] perms = {
				Manifest.permission.READ_CALL_LOG,
				Manifest.permission.PROCESS_OUTGOING_CALLS,
				Manifest.permission.CALL_PHONE,
				Manifest.permission.READ_CONTACTS,
				Manifest.permission.WRITE_CONTACTS,
				Manifest.permission.WRITE_CALL_LOG,
				Manifest.permission.RECORD_AUDIO,
				Manifest.permission.READ_PHONE_STATE,
				Manifest.permission.POST_NOTIFICATIONS,
				null
				};
			if (Integer.parseInt(Build.VERSION.SDK) >= 31)
				perms[perms.length-1] = Manifest.permission.BLUETOOTH_CONNECT;
			for(String perm: perms)
				if (perm != null && checkSelfPermission(perm) != PackageManager.PERMISSION_GRANTED) {
					if (permd == null || !permd.isShowing())
					permd = new AlertDialog.Builder(this)
					.setMessage(R.string.permhelp)
					.setTitle("Permissions")
					.setIcon(R.drawable.icon22)
					.setCancelable(true)
					.setPositiveButton("OK",new DialogInterface.OnClickListener() {
		                public void onClick(DialogInterface dialog, int whichButton) {
		                	requestPermissions(perms,0);
		                }
		            })
		            .show();
			        return;
				}
    	}
    	
	    ContentResolver content = getContentResolver();
	    Cursor cursor = content.query(Calls.CONTENT_URI,
	            PROJECTION, Calls.NUMBER+" like ?", new String[] { "%@%" }, Calls.DEFAULT_SORT_ORDER);
	    if (sip_uri_box.getAdapter() instanceof CallsAdapter) {
	    	((CallsAdapter) sip_uri_box.getAdapter()).changeCursor(cursor);
	    } else {
	    	CallsAdapter adapter = new CallsAdapter(this, cursor);
	    	sip_uri_box.setAdapter(adapter);
	    	sip_uri_box2.setAdapter(adapter);
	    }

	    try {
	    	ListView recent = (ListView) findViewById(R.id.recent_list);
	    	View recentEmpty = findViewById(R.id.recent_empty);
	    	if (recent != null) {
	    		final List<RecentEntry> entries = loadRecentEntries(content);
	    		if (recentEmpty != null) {
	    			recentEmpty.setVisibility(entries.isEmpty() ? View.VISIBLE : View.GONE);
	    		}
	    		recent.setAdapter(new RecentsAdapter(this, entries, new RecentCallListener() {
	    			public void onCall(String number) {
	    				dialNumber(number);
	    			}
	    		}));
	    		recent.setOnItemClickListener(new OnItemClickListener() {
	    			public void onItemClick(AdapterView<?> parent, View view, int position, long id) {
	    				RecentEntry entry = (RecentEntry) parent.getItemAtPosition(position);
	    				if (entry != null) {
	    					dialNumber(entry.number);
	    				}
	    			}
	    		});
	    		recent.setOnItemLongClickListener(new OnItemLongClickListener() {
	    			public boolean onItemLongClick(AdapterView<?> parent, View view, int position, long id) {
	    				RecentEntry entry = (RecentEntry) parent.getItemAtPosition(position);
	    				if (entry != null) {
	    					sip_uri_box2.setText(entry.number);
	    					sip_uri_box2.setSelection(sip_uri_box2.getText().length());
	    					switchTab(true);
	    					return true;
	    				}
	    				return false;
	    			}
	    		});
	    	}
	    } catch (Exception e) {
	    	View recentEmpty = findViewById(R.id.recent_empty);
	    	if (recentEmpty != null) recentEmpty.setVisibility(View.VISIBLE);
	    }
	}
	
	public static class CallsCursor extends CursorWrapper {
		List<String> list;
		
		public int getCount() {
			return list.size();
		}
		
		public String getString(int i) {
			return list.get(getPosition());
		}
		
		public CallsCursor(Cursor cursor) {
			super(cursor);
			list = new ArrayList<String>();
			for (int i = 0; i < cursor.getCount(); i++) {
				moveToPosition(i);
 		        String phoneNumber = super.getString(1);
		        String cachedName = super.getString(2);
		        if (cachedName != null && cachedName.trim().length() > 0)
		        	phoneNumber += " <" + cachedName + ">";
		        if (list.contains(phoneNumber)) continue;
				list.add(phoneNumber);
			}
			moveToFirst();
		}
		
	}
	
	public static class CallsAdapter extends CursorAdapter implements Filterable {
	    public CallsAdapter(Context context, Cursor c) {
	        super(context, c);
	        mContent = context.getContentResolver();
	    }
	
	    public View newView(Context context, Cursor cursor, ViewGroup parent) {
	        final LayoutInflater inflater = LayoutInflater.from(context);
	        final TextView view = (TextView) inflater.inflate(
	                android.R.layout.simple_dropdown_item_1line, parent, false);
	    	String phoneNumber = cursor.getString(1); 
	        view.setText(phoneNumber);
	        return view;
	    }
	
	    @Override
	    public void bindView(View view, Context context, Cursor cursor) {
	    	String phoneNumber = cursor.getString(1);
	        ((TextView) view).setText(phoneNumber);
	    }
	
	    @Override
	    public String convertToString(Cursor cursor) {
	    	String phoneNumber = cursor.getString(1);
	    	if (phoneNumber.contains(" <"))
	    		phoneNumber = phoneNumber.substring(0,phoneNumber.indexOf(" <"));
	        return phoneNumber;
	    }
	
	    @Override
	    public Cursor runQueryOnBackgroundThread(CharSequence constraint) {
	        if (getFilterQueryProvider() != null) {
	            return new CallsCursor(getFilterQueryProvider().runQuery(constraint));
	        }
	
	        StringBuilder buffer;
	        String[] args;
	        buffer = new StringBuilder();
	        buffer.append(Calls.NUMBER);
	        buffer.append(" LIKE ? OR ");
	        buffer.append(Calls.CACHED_NAME);
	        buffer.append(" LIKE ?");
	        String arg = "%" + (constraint != null && constraint.length() > 0?
       				constraint.toString() : "@") + "%";
	        args = new String[] { arg, arg};
	
	        return new CallsCursor(mContent.query(Calls.CONTENT_URI, PROJECTION,
	                buffer.toString(), args,
	                Calls.NUMBER + " asc"));
	    }
	
	    private ContentResolver mContent;        
	}
	
	private static final String[] PROJECTION = new String[] {
        Calls._ID,
        Calls.NUMBER,
        Calls.CACHED_NAME
	};

	private static final String[] RECENT_PROJECTION = new String[] {
        Calls._ID,
        Calls.NUMBER,
        Calls.CACHED_NAME,
        Calls.DATE,
        Calls.TYPE
	};

	interface RecentCallListener {
		void onCall(String number);
	}

	static class RecentEntry {
		final String number;
		final String name;
		final long date;
		final int type;
		int count;

		RecentEntry(String number, String name, long date, int type) {
			this.number = number;
			this.name = name;
			this.date = date;
			this.type = type;
			this.count = 1;
		}
	}

	private List<RecentEntry> loadRecentEntries(ContentResolver content) {
		List<RecentEntry> entries = new ArrayList<RecentEntry>();
		Cursor c = null;
		try {
			c = content.query(Calls.CONTENT_URI, RECENT_PROJECTION, null, null, Calls.DATE + " DESC");
			if (c == null) return entries;
			int idxNum = c.getColumnIndex(Calls.NUMBER);
			int idxName = c.getColumnIndex(Calls.CACHED_NAME);
			int idxDate = c.getColumnIndex(Calls.DATE);
			int idxType = c.getColumnIndex(Calls.TYPE);
			int scanned = 0;
			while (c.moveToNext() && scanned < 150 && entries.size() < 60) {
				scanned++;
				String number = idxNum >= 0 ? c.getString(idxNum) : null;
				if (number == null || number.trim().length() == 0) continue;
				String name = idxName >= 0 ? c.getString(idxName) : null;
				long date = idxDate >= 0 ? c.getLong(idxDate) : 0L;
				int type = idxType >= 0 ? c.getInt(idxType) : Calls.OUTGOING_TYPE;

				if (!entries.isEmpty()) {
					RecentEntry prev = entries.get(entries.size() - 1);
					if (prev.number.equals(number)) {
						prev.count++;
						continue;
					}
				}
				entries.add(new RecentEntry(number, name, date, type));
			}
		} finally {
			if (c != null) c.close();
		}
		return entries;
	}

	private void dialNumber(String number) {
		if (number == null) return;
		sip_uri_box2.setText(number);
		call_menu(sip_uri_box2);
	}

	/** Grouped recent calls with avatars, call-type arrows, and timestamps. */
	public static class RecentsAdapter extends BaseAdapter {
		private static final int[] AVATAR_COLORS = new int[] {
			0xFF28436E, 0xFF1F544C, 0xFF47336B,
			0xFF5E3A2B, 0xFF234D66, 0xFF592D4B
		};

		private final Context context;
		private final List<RecentEntry> items;
		private final RecentCallListener callListener;

		RecentsAdapter(Context context, List<RecentEntry> items, RecentCallListener callListener) {
			this.context = context;
			this.items = items;
			this.callListener = callListener;
		}

		public int getCount() {
			return items.size();
		}

		public Object getItem(int position) {
			return items.get(position);
		}

		public long getItemId(int position) {
			return position;
		}

		private static String formatTime(Context ctx, long timeMs) {
			if (timeMs <= 0) return "";
			long now = System.currentTimeMillis();
			long diff = now - timeMs;
			if (diff >= 0 && diff < DateUtils.MINUTE_IN_MILLIS) {
				return "Just now";
			}
			if (DateUtils.isToday(timeMs)) {
				return DateUtils.formatDateTime(ctx, timeMs, DateUtils.FORMAT_SHOW_TIME);
			}
			if (diff > 0 && diff < 2 * DateUtils.DAY_IN_MILLIS && DateUtils.isToday(timeMs + DateUtils.DAY_IN_MILLIS)) {
				return "Yesterday";
			}
			return DateUtils.formatDateTime(ctx, timeMs, DateUtils.FORMAT_SHOW_DATE | DateUtils.FORMAT_ABBREV_MONTH);
		}

		private static class ViewHolder {
			View avatarBg;
			TextView avatarText;
			ImageView avatarIcon;
			TextView title;
			TextView countView;
			ImageView typeIcon;
			TextView subtitle;
			View callBtn;
		}

		public View getView(int position, View convertView, ViewGroup parent) {
			View view = convertView;
			ViewHolder h;
			if (view == null) {
				view = LayoutInflater.from(context).inflate(R.layout.item_recent_call, parent, false);
				h = new ViewHolder();
				h.avatarBg = view.findViewById(R.id.recent_avatar_bg);
				h.avatarText = (TextView) view.findViewById(R.id.recent_avatar_text);
				h.avatarIcon = (ImageView) view.findViewById(R.id.recent_avatar_icon);
				h.title = (TextView) view.findViewById(R.id.recent_title);
				h.countView = (TextView) view.findViewById(R.id.recent_count);
				h.typeIcon = (ImageView) view.findViewById(R.id.recent_type_icon);
				h.subtitle = (TextView) view.findViewById(R.id.recent_subtitle);
				h.callBtn = view.findViewById(R.id.recent_call_btn);
				if (h.avatarBg.getBackground() != null) {
					h.avatarBg.setBackground(h.avatarBg.getBackground().mutate());
				}
				view.setTag(h);
			} else {
				h = (ViewHolder) view.getTag();
			}
			final RecentEntry item = items.get(position);
			boolean hasName = item.name != null && item.name.trim().length() > 0;
			boolean isMissed = item.type == Calls.MISSED_TYPE;

			String hashKey = hasName ? item.name.trim() : item.number;
			int colorIdx = Math.abs(hashKey.hashCode()) % AVATAR_COLORS.length;
			Drawable bg = h.avatarBg.getBackground();
			if (bg != null) {
				bg.setColorFilter(AVATAR_COLORS[colorIdx], PorterDuff.Mode.SRC_IN);
			}

			if (hasName) {
				char first = Character.toUpperCase(item.name.trim().charAt(0));
				h.avatarText.setText(String.valueOf(first));
				h.avatarText.setVisibility(View.VISIBLE);
				h.avatarIcon.setVisibility(View.GONE);
				h.title.setText(item.name.trim());
			} else {
				h.avatarText.setVisibility(View.GONE);
				h.avatarIcon.setVisibility(View.VISIBLE);
				h.title.setText(item.number);
			}

			h.title.setTextColor(isMissed ? 0xFFFF453A : 0xFFFFFFFF);

			if (item.count > 1) {
				h.countView.setText("(" + item.count + ")");
				h.countView.setVisibility(View.VISIBLE);
			} else {
				h.countView.setVisibility(View.GONE);
			}

			String typeLabel;
			if (item.type == Calls.INCOMING_TYPE) {
				h.typeIcon.setImageResource(R.drawable.ic_vec_call_incoming);
				h.typeIcon.setColorFilter(0xFF0A84FF, PorterDuff.Mode.SRC_IN);
				typeLabel = "Incoming";
			} else if (item.type == Calls.MISSED_TYPE) {
				h.typeIcon.setImageResource(R.drawable.ic_vec_call_missed);
				h.typeIcon.setColorFilter(0xFFFF453A, PorterDuff.Mode.SRC_IN);
				typeLabel = "Missed";
			} else {
				h.typeIcon.setImageResource(R.drawable.ic_vec_call_outgoing);
				h.typeIcon.setColorFilter(0xFF30D158, PorterDuff.Mode.SRC_IN);
				typeLabel = "Outgoing";
			}

			String timeStr = formatTime(context, item.date);
			String detail = hasName ? item.number : typeLabel;
			if (timeStr.length() > 0) {
				h.subtitle.setText(detail + "  \u00B7  " + timeStr);
			} else {
				h.subtitle.setText(detail);
			}

			h.callBtn.setOnClickListener(new View.OnClickListener() {
				public void onClick(View v) {
					if (callListener != null) callListener.onCall(item.number);
				}
			});

			return view;
		}
	}

	@Override
	public void onCreate(Bundle icicle) {
		super.onCreate(icicle);

		requestWindowFeature(Window.FEATURE_NO_TITLE);
		setContentView(R.layout.sipdroid);
		if (Build.VERSION.SDK_INT >= 21) {
			getWindow().setNavigationBarColor(getResources().getColor(R.color.bg_canvas));
		}
		statusDot = (ImageView) findViewById(R.id.status_dot);
		statusPill = findViewById(R.id.status_pill);
		statusText = (TextView) findViewById(R.id.status_text);
		sip_uri_box = (AutoCompleteTextView) findViewById(R.id.txt_callee);
		sip_uri_box2 = (AutoCompleteTextView) findViewById(R.id.txt_callee2);
		if (Build.VERSION.SDK_INT >= 21) {
			sip_uri_box2.setShowSoftInputOnFocus(false);
		}
		sip_uri_box.setOnKeyListener(new OnKeyListener() {
		    public boolean onKey(View v, int keyCode, KeyEvent event) {
		        if (event.getAction() == KeyEvent.ACTION_DOWN &&
		        		keyCode == KeyEvent.KEYCODE_ENTER) {
		          call_menu(sip_uri_box);
		          return true;
		        }
		        return false;
		    }
		});
		sip_uri_box.setOnItemClickListener(new OnItemClickListener() {
			public void onItemClick(AdapterView<?> arg0, View arg1, int arg2,
					long arg3) {
				call_menu(sip_uri_box);
			}
		});
		sip_uri_box2.setOnKeyListener(new OnKeyListener() {
		    public boolean onKey(View v, int keyCode, KeyEvent event) {
		        if (event.getAction() == KeyEvent.ACTION_DOWN &&
		        		keyCode == KeyEvent.KEYCODE_ENTER) {
		          call_menu(sip_uri_box2);
		          return true;
		        }
		        return false;
		    }
		});
		sip_uri_box2.setOnItemClickListener(new OnItemClickListener() {
			public void onItemClick(AdapterView<?> arg0, View arg1, int arg2,
					long arg3) {
				call_menu(sip_uri_box2);
			}
		});
		on(this,true);

		callButton = findViewById(R.id.call_button);
		callButton.setOnClickListener(new View.OnClickListener() {
			public void onClick(View v) {
				v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
				if (sip_uri_box.getVisibility() == View.VISIBLE && sip_uri_box.getText().length() > 0) {
					call_menu(sip_uri_box);
				} else {
					call_menu(sip_uri_box2.getText().length() > 0 ? sip_uri_box2 : sip_uri_box);
				}
			}
		});

		View recentsTab = findViewById(R.id.recents_tab);
		View keypadTab = findViewById(R.id.keypad_tab);
		recentsPanel = findViewById(R.id.recents_panel);
		keypadPanel = findViewById(R.id.keypad_panel);
		recentsTabPill = recentsTab;
		keypadTabPill = keypadTab;
		recentsTabIcon = (ImageView) findViewById(R.id.recents_tab_icon);
		keypadTabIcon = (ImageView) findViewById(R.id.keypad_tab_icon);
		recentsTabLabel = (TextView) findViewById(R.id.recents_tab_label);
		keypadTabLabel = (TextView) findViewById(R.id.keypad_tab_label);
		sipModeButton = (ImageButton) findViewById(R.id.sip_mode_button);

		if (recentsTab != null && keypadTab != null && keypadPanel != null) {
			recentsTab.setOnClickListener(new View.OnClickListener() {
				public void onClick(View v) {
					switchTab(false);
				}
			});
			keypadTab.setOnClickListener(new View.OnClickListener() {
				public void onClick(View v) {
					switchTab(true);
				}
			});
			hookKey(R.id.k0, "0");
			View key0 = findViewById(R.id.k0);
			if (key0 != null) {
				key0.setOnLongClickListener(new View.OnLongClickListener() {
					public boolean onLongClick(View v) {
						v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
						sip_uri_box2.append("+");
						return true;
					}
				});
			}
			hookKey(R.id.k1, "1");
			hookKey(R.id.k2, "2");
			hookKey(R.id.k3, "3");
			hookKey(R.id.k4, "4");
			hookKey(R.id.k5, "5");
			hookKey(R.id.k6, "6");
			hookKey(R.id.k7, "7");
			hookKey(R.id.k8, "8");
			hookKey(R.id.k9, "9");
			hookKey(R.id.kstar, "*");
			hookKey(R.id.kpound, "#");
			View keyDel = findViewById(R.id.kdel);
			keyDelButton = keyDel;
			if (keyDel != null) {
				keyDel.setOnClickListener(new View.OnClickListener() {
					public void onClick(View v) {
						v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
						int len = sip_uri_box2.getText().length();
						if (len > 0)
							sip_uri_box2.getText().delete(len - 1, len);
					}
				});
				keyDel.setOnLongClickListener(new View.OnLongClickListener() {
					public boolean onLongClick(View v) {
						v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
						sip_uri_box2.setText("");
						return true;
					}
				});
			}
			sip_uri_box2.addTextChangedListener(new TextWatcher() {
				public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
				public void onTextChanged(CharSequence s, int start, int before, int count) {}
				public void afterTextChanged(Editable s) {
					updateKeypadDisplayState(s == null ? 0 : s.length());
				}
			});
			updateKeypadDisplayState(sip_uri_box2.getText().length());
			if (sipModeButton != null) {
				sipModeButton.setOnClickListener(new View.OnClickListener() {
					public void onClick(View v) {
						boolean showSip = sip_uri_box.getVisibility() != View.VISIBLE;
						sip_uri_box.setVisibility(showSip ? View.VISIBLE : View.GONE);
						InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
						if (showSip) {
							sipModeButton.setColorFilter(getResources().getColor(R.color.accent_blue), PorterDuff.Mode.SRC_IN);
							sip_uri_box.requestFocus();
							if (imm != null) imm.showSoftInput(sip_uri_box, InputMethodManager.SHOW_IMPLICIT);
						} else {
							sipModeButton.setColorFilter(getResources().getColor(R.color.text_secondary), PorterDuff.Mode.SRC_IN);
							if (imm != null) imm.hideSoftInputFromWindow(sip_uri_box.getWindowToken(), 0);
						}
					}
				});
			}
		}

		final Context mContext = this;

		View settingsButton = findViewById(R.id.settings_button);
		settingsButton.setOnClickListener(new View.OnClickListener() {
			public void onClick(View v) {
				Intent myIntent = new Intent(mContext,org.sipdroid.sipua.ui.Settings.class);
				startActivity(myIntent);
			}
		});
		View exitButton = findViewById(R.id.exit_button);
		exitButton.setOnClickListener(new View.OnClickListener() {
			public void onClick(View v) {
				on(mContext,false);
				Receiver.engine(mContext).halt();
				Receiver.mSipdroidEngine = null;
				Receiver.reRegister(0);
				stopService(new Intent(mContext,RegisterService.class));
				finish();
			}
		});

		if (!PreferenceManager.getDefaultSharedPreferences(this).getBoolean(Settings.PREF_NOPORT, Settings.DEFAULT_NOPORT)) {
			boolean ask = false;
    		for (int i = 0; i < SipdroidEngine.LINES; i++) {
    			String j = (i!=0?""+i:"");
    			if (PreferenceManager.getDefaultSharedPreferences(this).getString(Settings.PREF_SERVER+j, Settings.DEFAULT_SERVER).equals(Settings.DEFAULT_SERVER)
    					&& PreferenceManager.getDefaultSharedPreferences(this).getString(Settings.PREF_USERNAME+j, Settings.DEFAULT_USERNAME).length() != 0 &&
    					PreferenceManager.getDefaultSharedPreferences(this).getString(Settings.PREF_PORT+j, Settings.DEFAULT_PORT).equals(Settings.DEFAULT_PORT))
    				ask = true;
    		}
    		if (ask)
			new AlertDialog.Builder(this)
				.setMessage(R.string.dialog_port)
	            .setPositiveButton(R.string.yes, new DialogInterface.OnClickListener() {
	                    public void onClick(DialogInterface dialog, int whichButton) {
	                		Editor edit = PreferenceManager.getDefaultSharedPreferences(mContext).edit();
	                		for (int i = 0; i < SipdroidEngine.LINES; i++) {
	                			String j = (i!=0?""+i:"");
	                			if (PreferenceManager.getDefaultSharedPreferences(mContext).getString(Settings.PREF_SERVER+j, Settings.DEFAULT_SERVER).equals(Settings.DEFAULT_SERVER)
	                					&& PreferenceManager.getDefaultSharedPreferences(mContext).getString(Settings.PREF_USERNAME+j, Settings.DEFAULT_USERNAME).length() != 0 &&
	                					PreferenceManager.getDefaultSharedPreferences(mContext).getString(Settings.PREF_PORT+j, Settings.DEFAULT_PORT).equals(Settings.DEFAULT_PORT))
	                				edit.putString(Settings.PREF_PORT+j, "5061");
	                		}
	                		edit.commit();
	                   		Receiver.engine(mContext).halt();
	               			Receiver.engine(mContext).StartEngine();
	                   }
	                })
	            .setNeutralButton(R.string.no, new DialogInterface.OnClickListener() {
	                    public void onClick(DialogInterface dialog, int whichButton) {
	
	                    }
	                })
	            .setNegativeButton(R.string.dontask, new DialogInterface.OnClickListener() {
	                    public void onClick(DialogInterface dialog, int whichButton) {
	                		Editor edit = PreferenceManager.getDefaultSharedPreferences(mContext).edit();
	                		edit.putBoolean(Settings.PREF_NOPORT, true);
	                		edit.commit();
	                    }
	                })
				.show();
		} else if (PreferenceManager.getDefaultSharedPreferences(this).getString(Settings.PREF_PREF, Settings.DEFAULT_PREF).equals(Settings.VAL_PREF_PSTN) &&
				!PreferenceManager.getDefaultSharedPreferences(this).getBoolean(Settings.PREF_NODEFAULT, Settings.DEFAULT_NODEFAULT))
			new AlertDialog.Builder(this)
				.setMessage(R.string.dialog_default)
	            .setPositiveButton(R.string.yes, new DialogInterface.OnClickListener() {
	                    public void onClick(DialogInterface dialog, int whichButton) {
	                		Editor edit = PreferenceManager.getDefaultSharedPreferences(mContext).edit();
	                		edit.putString(Settings.PREF_PREF, Settings.VAL_PREF_SIP);
	                		edit.commit();	
	                    }
	                })
	            .setNeutralButton(R.string.no, new DialogInterface.OnClickListener() {
	                    public void onClick(DialogInterface dialog, int whichButton) {
	
	                    }
	                })
	            .setNegativeButton(R.string.dontask, new DialogInterface.OnClickListener() {
	                    public void onClick(DialogInterface dialog, int whichButton) {
	                		Editor edit = PreferenceManager.getDefaultSharedPreferences(mContext).edit();
	                		edit.putBoolean(Settings.PREF_NODEFAULT, true);
	                		edit.commit();
	                    }
	                })
				.show();
	}

	public static boolean on(Context context) {
		return PreferenceManager.getDefaultSharedPreferences(context).getBoolean(Settings.PREF_ON, Settings.DEFAULT_ON);
	}

	public static void on(Context context,boolean on) {
		Editor edit = PreferenceManager.getDefaultSharedPreferences(context).edit();
		edit.putBoolean(Settings.PREF_ON, on);
		edit.commit();
        if (on) {
        	Receiver.engine(context).isRegistered();
        }
	}

	@Override
	public void onResume() {
		super.onResume();
		if (Receiver.call_state != UserAgent.UA_STATE_IDLE) Receiver.moveTop();
		updateStatusDot();
		statusHandler.postDelayed(statusUpdater, 2000);
	}

	@Override
	public void onPause() {
		super.onPause();
		statusHandler.removeCallbacks(statusUpdater);
		if (keypadToneGen != null) {
			keypadToneGen.release();
			keypadToneGen = null;
		}
	}

	private void switchTab(boolean showKeypad) {
		if (recentsPanel == null || keypadPanel == null) return;
		recentsPanel.setVisibility(showKeypad ? View.GONE : View.VISIBLE);
		keypadPanel.setVisibility(showKeypad ? View.VISIBLE : View.GONE);
		if (recentsTabPill != null) {
			recentsTabPill.setBackgroundResource(showKeypad ? 0 : R.drawable.bg_tab_selected);
		}
		if (keypadTabPill != null) {
			keypadTabPill.setBackgroundResource(showKeypad ? R.drawable.bg_tab_selected : 0);
		}
		int activeIcon = getResources().getColor(R.color.text_primary);
		int muted = getResources().getColor(R.color.text_secondary);
		int activeLabel = getResources().getColor(R.color.text_primary);
		if (recentsTabIcon != null) recentsTabIcon.setColorFilter(showKeypad ? muted : activeIcon, PorterDuff.Mode.SRC_IN);
		if (keypadTabIcon != null) keypadTabIcon.setColorFilter(showKeypad ? activeIcon : muted, PorterDuff.Mode.SRC_IN);
		if (recentsTabLabel != null) recentsTabLabel.setTextColor(showKeypad ? muted : activeLabel);
		if (keypadTabLabel != null) keypadTabLabel.setTextColor(showKeypad ? activeLabel : muted);
		if (!showKeypad && sip_uri_box != null) {
			InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
			if (imm != null) imm.hideSoftInputFromWindow(sip_uri_box.getWindowToken(), 0);
		}
	}

	void updateStatusDot() {
		if (statusDot == null) return;
		boolean registered = false;
		try {
			registered = Receiver.engine(this).isRegistered();
		} catch (Exception e) {
			// engine not started yet
		}
		statusDot.setBackgroundResource(registered ? R.drawable.dot_green : R.drawable.dot_red);
		if (statusPill != null) {
			statusPill.setBackgroundResource(registered ? R.drawable.bg_status_online : R.drawable.bg_status_offline);
		}
		if (statusText != null) {
			statusText.setText(registered ? "Online" : "Offline");
			statusText.setTextColor(registered ? 0xFF34D399 : 0xFFF87171);
		}
	}

	@Override
	public boolean onCreateOptionsMenu(Menu menu) {
		boolean result = super.onCreateOptionsMenu(menu);

		MenuItem m = menu.add(0, ABOUT_MENU_ITEM, 0, R.string.menu_about);
		m.setIcon(android.R.drawable.ic_menu_info_details);
		m = menu.add(0, EXIT_MENU_ITEM, 0, R.string.menu_exit);
		m.setIcon(android.R.drawable.ic_menu_close_clear_cancel);
		m = menu.add(0, CONFIGURE_MENU_ITEM, 0, R.string.menu_settings);
		m.setIcon(android.R.drawable.ic_menu_preferences);
						
		return result;
	}

	private void updateKeypadDisplayState(int len) {
		if (keyDelButton != null) {
			keyDelButton.setVisibility(len > 0 ? View.VISIBLE : View.INVISIBLE);
		}
		if (sip_uri_box2 != null) {
			float sizeSp;
			if (len <= 12) sizeSp = 36f;
			else if (len <= 16) sizeSp = 30f;
			else if (len <= 20) sizeSp = 25f;
			else sizeSp = 21f;
			sip_uri_box2.setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp);
		}
	}

	private void playKeypadTone(String value) {
		try {
			if (android.provider.Settings.System.getInt(getContentResolver(),
					android.provider.Settings.System.DTMF_TONE_WHEN_DIALING, 1) != 1) {
				return;
			}
			int tone = -1;
			if (value.length() == 1) {
				switch (value.charAt(0)) {
				case '0': tone = ToneGenerator.TONE_DTMF_0; break;
				case '1': tone = ToneGenerator.TONE_DTMF_1; break;
				case '2': tone = ToneGenerator.TONE_DTMF_2; break;
				case '3': tone = ToneGenerator.TONE_DTMF_3; break;
				case '4': tone = ToneGenerator.TONE_DTMF_4; break;
				case '5': tone = ToneGenerator.TONE_DTMF_5; break;
				case '6': tone = ToneGenerator.TONE_DTMF_6; break;
				case '7': tone = ToneGenerator.TONE_DTMF_7; break;
				case '8': tone = ToneGenerator.TONE_DTMF_8; break;
				case '9': tone = ToneGenerator.TONE_DTMF_9; break;
				case '*': tone = ToneGenerator.TONE_DTMF_S; break;
				case '#': tone = ToneGenerator.TONE_DTMF_P; break;
				}
			}
			if (tone < 0) return;
			if (keypadToneGen == null) {
				keypadToneGen = new ToneGenerator(AudioManager.STREAM_DTMF, 35);
			}
			keypadToneGen.startTone(tone, 70);
		} catch (Exception ignored) {
		}
	}

	private void hookKey(int id, final String value) {
		View v = findViewById(id);
		if (v != null) {
			v.setOnClickListener(new View.OnClickListener() {
				public void onClick(View view) {
					view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
					playKeypadTone(value);
					sip_uri_box2.append(value);
				}
			});
		}
	}

	void call_menu(AutoCompleteTextView view)
	{
		String target = view.getText().toString();
		if (m_AlertDlg != null) 
		{
			m_AlertDlg.cancel();
		}
		if (target.length() == 0)
			m_AlertDlg = new AlertDialog.Builder(this)
				.setMessage(R.string.empty)
				.setTitle(R.string.app_name)
				.setIcon(R.drawable.icon22)
				.setCancelable(true)
				.show();
		else if (!Receiver.engine(this).call(target,true))
			m_AlertDlg = new AlertDialog.Builder(this)
				.setMessage(R.string.notfast)
				.setTitle(R.string.app_name)
				.setIcon(R.drawable.icon22)
				.setCancelable(true)
				.show();
	}
	
	@Override
	public boolean onOptionsItemSelected(MenuItem item) {
		boolean result = super.onOptionsItemSelected(item);
		Intent intent = null;

		switch (item.getItemId()) {
		case ABOUT_MENU_ITEM:
			if (m_AlertDlg != null) 
			{
				m_AlertDlg.cancel();
			}
			m_AlertDlg = new AlertDialog.Builder(this)
			.setMessage(getString(R.string.about).replace("\\n","\n").replace("${VERSION}", getVersion(this)))
			.setTitle(getString(R.string.menu_about))
			.setIcon(R.drawable.icon22)
			.setCancelable(true)
			.show();
			break;
			
		case EXIT_MENU_ITEM: 
			on(this,false);
			Receiver.engine(this).halt();
			Receiver.mSipdroidEngine = null;
			Receiver.reRegister(0);
			stopService(new Intent(this,RegisterService.class));
			Receiver.changeTimestamps = new ArrayList<>();
			finish();
			break;
			
		case CONFIGURE_MENU_ITEM: {
			try {
				intent = new Intent(this, org.sipdroid.sipua.ui.Settings.class);
				startActivity(intent);
			} catch (ActivityNotFoundException e) {
			}
		}
			break;
		}

		return result;
	}
	
	public static String getVersion() {
		return getVersion(Receiver.mContext);
	}
	
	public static String getVersion(Context context) {
		final String unknown = "Unknown";
		
		if (context == null) {
			return unknown;
		}
		
		try {
	    	String ret = context.getPackageManager()
			   .getPackageInfo(context.getPackageName(), 0)
			   .versionName;
	    	if (ret.contains(" + "))
	    		ret = ret.substring(0,ret.indexOf(" + "))+"b";
	    	return ret;
		} catch(NameNotFoundException ex) {}
		
		return unknown;		
	}

	@Override
	public void onDismiss(DialogInterface dialog) {
		onResume();
	}
}
