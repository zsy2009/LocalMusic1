package org.musiccloud.android;

import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;

import androidx.recyclerview.widget.RecyclerView;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Takes over a song row's touch stream only after its normal long click succeeds. */
final class SongDragSelection extends RecyclerView.SimpleOnItemTouchListener {
    interface Changes {
        void toggle(List<Long> ids, int first, int count);
    }

    private final RecyclerView list;
    private final Changes changes;
    private final float density;
    private final int slop;
    private final Runnable scroll = this::scrollFrame;
    private List<LibraryScreen.Row> rows;
    private Set<Long> initial;
    private boolean adding;
    private int anchor, end;
    private float downY = Float.NaN;
    private float y;
    private boolean dragging;
    private int direction;
    private long started, lastFrame;
    private float remainder;

    SongDragSelection(RecyclerView list, Changes changes) {
        this.list = list;
        this.changes = changes;
        density = list.getResources().getDisplayMetrics().density;
        slop = ViewConfiguration.get(list.getContext()).getScaledTouchSlop();
        list.addOnItemTouchListener(this);
        list.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(View view) { }
            @Override public void onViewDetachedFromWindow(View view) { stop(); }
        });
    }

    void start(int position, List<LibraryScreen.Row> songs, Set<Long> selected) {
        if (Float.isNaN(downY)) return; // Keyboard or accessibility long click.
        rows = songs;
        anchor = end = position;
        initial = new HashSet<>(selected);
        adding = selected.contains(rows.get(anchor).song().id());
        list.getParent().requestDisallowInterceptTouchEvent(true);
    }

    void onRowsChanged(List<LibraryScreen.Row> current) {
        if (rows == null) return;
        // Playback and favorite changes can rebind rows without moving any songs.
        if (current.size() != rows.size()) { stop(); return; }
        for (int i = 0; i < rows.size(); i++) {
            if (!rows.get(i).sameItem(current.get(i))) { stop(); return; }
        }
    }

    void stop() {
        if (rows != null && list.getParent() != null) list.getParent().requestDisallowInterceptTouchEvent(false);
        rows = null;
        initial = null;
        downY = Float.NaN;
        dragging = false;
        setDirection(0);
    }

    @Override public boolean onInterceptTouchEvent(RecyclerView view, MotionEvent event) {
        if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
            stop();
            downY = event.getY();
            return false;
        }
        // The first intercepted move cancels the row and may not reach onTouchEvent.
        onTouchEvent(view, event);
        return rows != null;
    }

    @Override public void onTouchEvent(RecyclerView view, MotionEvent event) {
        if (dragging && event.getActionMasked() == MotionEvent.ACTION_UP) {
            y = event.getY();
            extend();
        }
        if (event.getActionMasked() != MotionEvent.ACTION_MOVE || event.getPointerCount() != 1) {
            stop();
            return;
        }
        if (rows == null) return;
        y = event.getY();
        if (!dragging && Math.abs(y - downY) <= slop) return;
        dragging = true;
        extend();
        int sign = (int) Math.signum(edgeDepth());
        setDirection(sign != 0 && list.canScrollVertically(sign) ? sign : 0);
    }

    private void extend() {
        if (list.getChildCount() == 0) return;
        int bottom = Math.min(list.getHeight(), list.getChildAt(list.getChildCount() - 1).getBottom());
        float hitY = Math.max(0, Math.min(y, bottom - 1));
        View child = list.findChildViewUnder(list.getWidth() / 2f, hitY);
        if (child == null) return;
        int next = list.getChildAdapterPosition(child);
        if (next == RecyclerView.NO_POSITION || next == end) return;

        // Only rows entering or leaving the range change. Crossing the anchor can do both.
        int first = Math.min(end, next);
        int last = Math.max(end, next);
        List<Long> toggles = new ArrayList<>();
        for (int i = first; i <= last; i++) {
            boolean before = i >= Math.min(anchor, end) && i <= Math.max(anchor, end);
            boolean after = i >= Math.min(anchor, next) && i <= Math.max(anchor, next);
            if (before == after) continue;
            long id = rows.get(i).song().id();
            if (initial.contains(id) != adding) toggles.add(id);
        }
        end = next;
        if (!toggles.isEmpty()) changes.toggle(toggles, first, last - first + 1);
    }

    private float edgeDepth() {
        float height = list.getHeight();
        float edge = Math.min(72 * density, height / 4);
        if (edge <= 0) return 0;
        if (y < edge) return Math.max(-1, y / edge - 1);
        if (y > height - edge) return Math.min(1, (y - height) / edge + 1);
        return 0;
    }

    private void setDirection(int sign) {
        if (direction == sign) return;
        list.removeCallbacks(scroll);
        direction = sign;
        remainder = 0;
        if (sign != 0) {
            started = lastFrame = SystemClock.uptimeMillis();
            list.postOnAnimation(scroll);
        }
    }

    private void scrollFrame() {
        if (rows == null || !list.isShown()) { stop(); return; }
        float depth = edgeDepth();
        if (direction * depth <= 0 || !list.canScrollVertically(direction)) {
            setDirection(0);
            return;
        }
        long now = SystemClock.uptimeMillis();
        float ramp = Math.min(1f, (now - started) / 600f);
        float speed = 80 + depth * depth * (360 + 1000 * ramp); // dp/s
        remainder += speed * density * Math.min(32, now - lastFrame) / 1000f;
        lastFrame = now;
        int pixels = (int) remainder;
        if (pixels > 0) {
            remainder -= pixels;
            list.scrollBy(0, direction * pixels);
            extend();
        }
        list.postOnAnimation(scroll);
    }
}
