package com.relayhelp.phase1;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Role picker for the same-Wi-Fi screen-share prototype. */
public final class MainActivity extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setGravity(Gravity.CENTER_HORIZONTAL);
        layout.setPadding(32, 48, 32, 32);

        TextView title = new TextView(this);
        title.setText(R.string.app_name);
        title.setTextSize(24);
        layout.addView(title, matchWrap());

        TextView description = new TextView(this);
        description.setText(R.string.home_description);
        description.setTextSize(16);
        description.setPadding(0, 24, 0, 24);
        layout.addView(description, matchWrap());

        Button share = new Button(this);
        share.setText(R.string.share_this_phone);
        share.setOnClickListener(view -> startActivity(new Intent(this, ShareActivity.class)));
        layout.addView(share, matchWrap());

        Button control = new Button(this);
        control.setText(R.string.control_another_phone);
        control.setOnClickListener(view -> startActivity(new Intent(this, ControlActivity.class)));
        layout.addView(control, matchWrap());

        setContentView(layout);
    }

    private LinearLayout.LayoutParams matchWrap() {
        return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }
}
