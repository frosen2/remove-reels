package com.removereels;

import android.app.Activity;
import android.app.TimePickerDialog;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.text.TextUtils;
import android.text.format.DateFormat;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.Switch;
import android.widget.TextView;

import java.util.Calendar;

public class MainActivity extends Activity {

    /** Day bits in display order, Monday first; bit 0 is Sunday. */
    private static final int[] DAY_ORDER = {1, 2, 3, 4, 5, 6, 0};
    private static final String[] DAY_LETTERS = {"S", "M", "T", "W", "T", "F", "S"};
    private static final String[] DAY_SHORT = {"Sun", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat"};

    private Switch blockSwitch;
    private TextView toggleStatus;
    private View setupCard;
    private View serviceOk;

    private Switch scheduleSwitch;
    private TextView scheduleStatus;
    private Button scheduleStartButton;
    private Button scheduleEndButton;
    private final TextView[] dayChips = new TextView[7];

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        blockSwitch = findViewById(R.id.block_switch);
        toggleStatus = findViewById(R.id.toggle_status);
        setupCard = findViewById(R.id.setup_card);
        serviceOk = findViewById(R.id.service_ok);

        blockSwitch.setOnCheckedChangeListener((button, checked) -> {
            Prefs.setBlocking(this, checked);
            refresh();
        });
        findViewById(R.id.toggle_card).setOnClickListener(v -> blockSwitch.toggle());

        setUpSchedule();

        findViewById(R.id.open_accessibility).setOnClickListener(v ->
                startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
        findViewById(R.id.open_app_info).setOnClickListener(v ->
                startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", getPackageName(), null))));
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
    }

    private void refresh() {
        boolean blocking = Prefs.isBlocking(this);
        boolean serviceOn = isServiceEnabled();

        if (blockSwitch.isChecked() != blocking) blockSwitch.setChecked(blocking);

        if (!serviceOn) {
            toggleStatus.setText("Finish setup below first");
        } else if (blocking) {
            toggleStatus.setText("On: Reels tab is hidden");
        } else {
            toggleStatus.setText("Off: Instagram is normal");
        }
        setupCard.setVisibility(serviceOn ? View.GONE : View.VISIBLE);
        serviceOk.setVisibility(serviceOn ? View.VISIBLE : View.GONE);

        refreshSchedule(serviceOn);
    }

    private void setUpSchedule() {
        scheduleSwitch = findViewById(R.id.schedule_switch);
        scheduleStatus = findViewById(R.id.schedule_status);
        scheduleStartButton = findViewById(R.id.schedule_start);
        scheduleEndButton = findViewById(R.id.schedule_end);

        scheduleSwitch.setOnCheckedChangeListener((button, checked) -> {
            Prefs.setScheduleOn(this, checked);
            refresh();
        });
        findViewById(R.id.schedule_toggle_row).setOnClickListener(v -> scheduleSwitch.toggle());

        scheduleStartButton.setOnClickListener(v -> pickTime(true));
        scheduleEndButton.setOnClickListener(v -> pickTime(false));

        LinearLayout row = findViewById(R.id.schedule_days);
        int size = Math.round(40 * getResources().getDisplayMetrics().density);
        for (int i = 0; i < DAY_ORDER.length; i++) {
            int bit = DAY_ORDER[i];
            TextView chip = new TextView(this);
            chip.setText(DAY_LETTERS[bit]);
            chip.setGravity(Gravity.CENTER);
            chip.setTextSize(15);
            chip.setBackgroundResource(R.drawable.day_chip);
            chip.setContentDescription(DAY_SHORT[bit]);
            chip.setOnClickListener(v -> {
                int days = Prefs.scheduleDays(this) ^ (1 << bit);
                Prefs.setSchedule(this, Prefs.scheduleStart(this), Prefs.scheduleEnd(this), days);
                refresh();
            });
            // Spread the seven circles evenly across the row.
            LinearLayout.LayoutParams cell = new LinearLayout.LayoutParams(0, size, 1f);
            LinearLayout holder = new LinearLayout(this);
            holder.setGravity(Gravity.CENTER);
            holder.addView(chip, new LinearLayout.LayoutParams(size, size));
            row.addView(holder, cell);
            dayChips[bit] = chip;
        }
    }

    private void pickTime(boolean isStart) {
        int current = isStart ? Prefs.scheduleStart(this) : Prefs.scheduleEnd(this);
        new TimePickerDialog(this, (picker, hour, minute) -> {
            int value = hour * 60 + minute;
            int start = isStart ? value : Prefs.scheduleStart(this);
            int end = isStart ? Prefs.scheduleEnd(this) : value;
            Prefs.setSchedule(this, start, end, Prefs.scheduleDays(this));
            refresh();
        }, current / 60, current % 60, DateFormat.is24HourFormat(this)).show();
    }

    private void refreshSchedule(boolean serviceOn) {
        boolean on = Prefs.isScheduleOn(this);
        int start = Prefs.scheduleStart(this);
        int end = Prefs.scheduleEnd(this);
        int days = Prefs.scheduleDays(this);

        if (scheduleSwitch.isChecked() != on) scheduleSwitch.setChecked(on);
        scheduleStartButton.setText(formatTime(this, start));
        scheduleEndButton.setText(formatTime(this, end));

        int textOn = getColor(android.R.color.white);
        int textOff = getColor(R.color.text);
        for (int bit = 0; bit < 7; bit++) {
            boolean selected = (days & (1 << bit)) != 0;
            dayChips[bit].setSelected(selected);
            dayChips[bit].setTextColor(selected ? textOn : textOff);
        }

        if (!serviceOn) {
            scheduleStatus.setText("Finish setup below first");
        } else if (!on) {
            scheduleStatus.setText("Off");
        } else if (days == 0) {
            scheduleStatus.setText("On, but no days are picked");
        } else if (Prefs.isInstagramLockedNow(this)) {
            scheduleStatus.setText("DMs only right now");
        } else {
            scheduleStatus.setText("On: " + describeDays(days));
        }
    }

    private static String describeDays(int days) {
        if (days == 0b1111111) return "every day";
        if (days == 0b0111110) return "weekdays";
        if (days == 0b1000001) return "weekends";
        StringBuilder sb = new StringBuilder();
        for (int bit : DAY_ORDER) {
            if ((days & (1 << bit)) == 0) continue;
            if (sb.length() > 0) sb.append(", ");
            sb.append(DAY_SHORT[bit]);
        }
        return sb.toString();
    }

    /** Formats minutes-after-midnight using the phone's 12/24-hour setting. */
    static String formatTime(Context context, int minutes) {
        Calendar c = Calendar.getInstance();
        c.set(Calendar.HOUR_OF_DAY, minutes / 60);
        c.set(Calendar.MINUTE, minutes % 60);
        return DateFormat.getTimeFormat(context).format(c.getTime());
    }

    private boolean isServiceEnabled() {
        String enabled = Settings.Secure.getString(getContentResolver(),
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        if (TextUtils.isEmpty(enabled)) return false;
        ComponentName me = new ComponentName(this, ReelsBlockerService.class);
        TextUtils.SimpleStringSplitter splitter = new TextUtils.SimpleStringSplitter(':');
        splitter.setString(enabled);
        for (String entry : splitter) {
            ComponentName cn = ComponentName.unflattenFromString(entry);
            if (me.equals(cn)) return true;
        }
        return false;
    }
}
