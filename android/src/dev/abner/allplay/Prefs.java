package dev.abner.allplay;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * 사용자 설정 단일 집중점 (마감 트랙 S). SharedPreferences("allplay_settings") 정적 헬퍼.
 *
 * <p>기본값은 통합 이전 하드코딩과 1:1 동일하다 — 배선 전까지 동작이 변하지 않는다.
 * 값을 읽는 소비자(getter) 배선 지점은 아래 표를 따른다(후속 통합 트랙이 수행).
 *
 * <h3>배선 지점 목록 (후속 통합 트랙용)</h3>
 * <ul>
 *   <li><b>seekJumpSec</b> → {@link GestureController#handleDoubleTap}/{@code accumulateSeekTap}
 *       의 하드코딩 {@code 10}(초). 현재 {@code mpv.seekRelative(dir * 10)} 및 누적 {@code += 10}.</li>
 *   <li><b>seekAccelDiv</b> → {@link GestureController} 세로 시크 가속:
 *       {@code clamp(velMagDp / 4.0, ...)}의 제수 {@code 4.0}. 낮을수록 민감.</li>
 *   <li><b>speedMax</b> → {@link MainActivity} 배속 버튼 순환 상한. 현재
 *       {@code 1.0 → 1.5 → 2.0 → 1.0} 하드코딩. 상한값(1.5/2.0/3.0/4.0)에 따라 순환 계단 결정.</li>
 *   <li><b>subFontSize</b> → {@link MpvController} 초기화 시
 *       {@code mpv.setOptionString("sub-font-size", "55")}의 {@code 55}.</li>
 *   <li><b>overlayTimeoutMs</b> → {@link MainActivity#OVERLAY_TIMEOUT_MS}(현재 {@code 3500L}).
 *       {@code scheduleAutoHide()}가 소비.</li>
 *   <li><b>volBrightSensitivity</b> → {@link GestureController}의
 *       {@code VOLUME_SENSITIVITY}(현재 {@code 5f}) 및 밝기 감도 공통 계수.</li>
 *   <li><b>doubleTapZoneEnabled</b> → {@link GestureController#handleDoubleTap} 좌/우 존
 *       (±시크) 활성 여부. false면 더블탭은 중앙 동작(재생 토글)만.</li>
 * </ul>
 *
 * <p>소비 패턴 권장: GestureController는 생성자에서 Prefs를 1회 읽어 필드에 담고,
 * MpvController는 초기화 시 sub-font-size를 Prefs에서 읽으며, MainActivity는
 * OVERLAY_TIMEOUT/배속 상한을 Prefs에서 읽는다. (이 트랙은 배선하지 않음 — 프레임워크만 제공.)
 */
final class Prefs {

    static final String FILE = "allplay_settings";

    // 키
    static final String K_SEEK_JUMP_SEC = "seekJumpSec";
    static final String K_SEEK_ACCEL_DIV = "seekAccelDiv";
    static final String K_SPEED_MAX = "speedMax";
    static final String K_SUB_FONT_SIZE = "subFontSize";
    static final String K_OVERLAY_TIMEOUT_MS = "overlayTimeoutMs";
    static final String K_VOL_BRIGHT_SENS = "volBrightSensitivity";
    static final String K_DOUBLE_TAP_ZONE = "doubleTapZoneEnabled";
    static final String K_EQ_PRESET="eqPreset10", K_EQ_CUSTOM="eqCustom10";
    static final String NIGHT="night", REPLAY="replayGain";
    // 재생 모드(4단): 0=다음없음 1=현재반복 2=순차 3=랜덤. MpvController.MODE_* 와 1:1.
    static final String K_PLAYBACK_MODE = "playbackMode";

    // 기본값 (현재 하드코딩과 동일)
    static final int DEF_SEEK_JUMP_SEC = 10;
    static final float DEF_SEEK_ACCEL_DIV = 4.0f;
    static final float DEF_SPEED_MAX = 2.0f;
    static final int DEF_SUB_FONT_SIZE = 55;
    static final int DEF_OVERLAY_TIMEOUT_MS = 3500;
    static final float DEF_VOL_BRIGHT_SENS = 5.0f;
    static final boolean DEF_DOUBLE_TAP_ZONE = true;
    // 기본 = 2(순차) — 기존 create() keep-open=yes·무loop 동작과 정확히 동일(회귀 없음).
    static final int DEF_PLAYBACK_MODE = 2;

    // 범위 (SettingsActivity SeekBar 매핑과 clamp 공용)
    static final int MIN_SEEK_JUMP_SEC = 5,    MAX_SEEK_JUMP_SEC = 60;
    static final float MIN_SEEK_ACCEL_DIV = 2f, MAX_SEEK_ACCEL_DIV = 8f;
    static final int MIN_SUB_FONT_SIZE = 30,   MAX_SUB_FONT_SIZE = 90;
    static final int MIN_OVERLAY_TIMEOUT_MS = 1500, MAX_OVERLAY_TIMEOUT_MS = 10000;
    static final float MIN_VOL_BRIGHT_SENS = 2f, MAX_VOL_BRIGHT_SENS = 10f;
    /** speedMax 허용 계단 (순환 상한 후보). */
    static final float[] SPEED_MAX_STEPS = { 1.5f, 2.0f, 3.0f, 4.0f };

    static final int EQ_BANDS=10, EQ_GAIN_MIN=-12, EQ_GAIN_MAX=12;
    static final int EQ_PRESET_CUSTOM=4;
    static final int[][] EQ_PRESETS={
        new int[10],
        {6,6,4,2,0,0,0,0,0,0},
        {-2,-2,-1,0,1,3,4,2,0,0},
        {0,0,0,0,0,0,1,2,3,4},
        new int[10]
    };
    private static final int[][] OLD={
        { 0,  0,  0,  0,  0},   // 0 플랫
        { 8,  6,  4,  1,  0},   // 1 베이스 부스트
        {10,  8,  3,  0, -1},   // 2 딥 베이스
        {-2, -1,  0,  3,  4},   // 3 보컬
        { 3,  2,  0,  1,  2},   // 4 클래식
        { 5,  3, -1,  2,  4},   // 5 락
        { 4,  2, -1,  1,  3},   // 6 재즈
        { 7,  5,  0, -1,  2},   // 7 일렉트로닉
        {-4, -2,  1,  4,  5},   // 8 팟캐스트
        { 0,  0,  0,  0,  0},   // 9 커스텀 (eqCustom로 대체)
    };

    private Prefs() {}

    private static SharedPreferences sp(Context ctx) {
        return ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }

    static final String K_SUB_POSITION="subPosition", K_SUB_SCALE="subScale";
    static int subPosition(Context ctx){return clampInt(sp(ctx).getInt(K_SUB_POSITION,95),0,150);}
    static float subScale(Context ctx){return clampFloat(sp(ctx).getFloat(K_SUB_SCALE,1f),.2f,8f);}

    // --- getter ---

    static int seekJumpSec(Context ctx) {
        return clampInt(sp(ctx).getInt(K_SEEK_JUMP_SEC, DEF_SEEK_JUMP_SEC),
                MIN_SEEK_JUMP_SEC, MAX_SEEK_JUMP_SEC);
    }

    static float seekAccelDiv(Context ctx) {
        return clampFloat(sp(ctx).getFloat(K_SEEK_ACCEL_DIV, DEF_SEEK_ACCEL_DIV),
                MIN_SEEK_ACCEL_DIV, MAX_SEEK_ACCEL_DIV);
    }

    static float speedMax(Context ctx) {
        return snapSpeedMax(sp(ctx).getFloat(K_SPEED_MAX, DEF_SPEED_MAX));
    }

    static int subFontSize(Context ctx) {
        return clampInt(sp(ctx).getInt(K_SUB_FONT_SIZE, DEF_SUB_FONT_SIZE),
                MIN_SUB_FONT_SIZE, MAX_SUB_FONT_SIZE);
    }

    static int overlayTimeoutMs(Context ctx) {
        return clampInt(sp(ctx).getInt(K_OVERLAY_TIMEOUT_MS, DEF_OVERLAY_TIMEOUT_MS),
                MIN_OVERLAY_TIMEOUT_MS, MAX_OVERLAY_TIMEOUT_MS);
    }

    static float volBrightSensitivity(Context ctx) {
        return clampFloat(sp(ctx).getFloat(K_VOL_BRIGHT_SENS, DEF_VOL_BRIGHT_SENS),
                MIN_VOL_BRIGHT_SENS, MAX_VOL_BRIGHT_SENS);
    }

    static boolean doubleTapZoneEnabled(Context ctx) {
        return sp(ctx).getBoolean(K_DOUBLE_TAP_ZONE, DEF_DOUBLE_TAP_ZONE);
    }

    /** 재생 모드 0~3(다음없음·현재반복·순차·랜덤). 범위 밖이면 기본(순차). */
    static int playbackMode(Context ctx) {
        return clampInt(sp(ctx).getInt(K_PLAYBACK_MODE, DEF_PLAYBACK_MODE), 0, 3);
    }

    // --- EQ(§2) ---

    static int[] expand(int[] old){
        if(old.length==10)return old.clone();
        int[] hz={60,230,910,3600,14000}, out=new int[10];
        for(int i=0;i<out.length;i++){
            double f=31.25*(1<<i);
            int b=1;
            while(b<4 && hz[b]<f)b++;
            double t=Math.log(f/hz[b-1])/Math.log((double)hz[b]/hz[b-1]);
            out[i]=(int)Math.round(old[b-1]+(old[b]-old[b-1])*Math.max(0,Math.min(1,t)));
        }
        return out;
    }
    private static int[] parse(String values,int n){
        String[] parts=values.split(",");
        int[] g=new int[n];
        for(int i=0;i<n && i<parts.length;i++){
            try{g[i]=clampInt(Integer.parseInt(parts[i].trim()),-12,12);}
            catch(NumberFormatException ignored){}
        }
        return g;
    }
    static int eqPreset(Context ctx){
        SharedPreferences p=sp(ctx);
        if(!p.contains(K_EQ_PRESET)){
            int old=clampInt(p.getInt("eqPreset",0),0,9);
            // Keep both a selected legacy preset and the user's separate curve.
            p.edit().putInt(K_EQ_PRESET,old==0?0:old==9?EQ_PRESET_CUSTOM:old+EQ_PRESET_CUSTOM).apply();
        }
        return clampInt(p.getInt(K_EQ_PRESET,0),0,EQ_PRESET_CUSTOM+8);
    }
    static int[] eqGains(Context ctx){return curve(ctx,eqPreset(ctx));}
    static int[] curve(Context ctx,int index){
        if(index>EQ_PRESET_CUSTOM)return expand(OLD[index-EQ_PRESET_CUSTOM]);
        if(index<EQ_PRESET_CUSTOM)return EQ_PRESETS[index].clone();
        SharedPreferences p=sp(ctx);
        if(p.contains(K_EQ_CUSTOM))return parse(p.getString(K_EQ_CUSTOM,""),10);
        return expand(parse(p.getString("eqCustom2",""),5));
    }
    // Active keys always describe the user's selection. While output is unverified,
    // keep one rollback point across edits, pause and process recreation.
    private static final String REQUEST="soundRequest", OLD_PRESET="confirmedPreset",
            OLD_CUSTOM="confirmedCustom", OLD_NIGHT="confirmedNight", OLD_MODE="confirmedReplay";

    static long soundRequest(Context ctx){return sp(ctx).getLong(REQUEST,0);}
    private static SharedPreferences.Editor forgetSoundRequest(SharedPreferences.Editor e){
        return e.remove(REQUEST).remove(OLD_PRESET).remove(OLD_CUSTOM).remove(OLD_NIGHT).remove(OLD_MODE);
    }
    static long saveSound(Context ctx,int preset,int[] gains,boolean night,int mode,boolean pending){
        SharedPreferences p=sp(ctx);
        SharedPreferences.Editor e=p.edit();
        long id=0;
        if(pending){
            if(soundRequest(ctx)==0){
                e.putInt(OLD_PRESET,eqPreset(ctx)).putString(OLD_CUSTOM,p.getString(K_EQ_CUSTOM,null))
                        .putBoolean(OLD_NIGHT,night(ctx)).putInt(OLD_MODE,replay(ctx));
            }
            id=System.nanoTime();
            e.putLong(REQUEST,id);
        }else forgetSoundRequest(e);
        if(preset==EQ_PRESET_CUSTOM){
            StringBuilder csv=new StringBuilder();
            for(int g:gains){if(csv.length()>0)csv.append(',');csv.append(g);}
            e.putString(K_EQ_CUSTOM,csv.toString());
        }
        e.putInt(K_EQ_PRESET,preset).putBoolean(NIGHT,night).putInt(REPLAY,mode).apply();
        return id;
    }
    static boolean resolveSound(Context ctx,long id,boolean accepted){
        if(id==0 || id!=soundRequest(ctx))return false;
        SharedPreferences p=sp(ctx);
        SharedPreferences.Editor e=p.edit();
        if(!accepted){
            e.putInt(K_EQ_PRESET,p.getInt(OLD_PRESET,0)).putString(K_EQ_CUSTOM,p.getString(OLD_CUSTOM,null))
                    .putBoolean(NIGHT,p.getBoolean(OLD_NIGHT,false)).putInt(REPLAY,p.getInt(OLD_MODE,0));
        }
        forgetSoundRequest(e).apply();
        return true;
    }
    static void resetSound(Context ctx){
        forgetSoundRequest(sp(ctx).edit()).putInt(K_EQ_PRESET,0).remove(K_EQ_CUSTOM)
                .remove("eqCustom2").putBoolean(NIGHT,false).putInt(REPLAY,0).apply();
    }
    static int replay(Context c){return clampInt(sp(c).getInt(REPLAY,0),0,2);}
    static final String HIGH_VIDEO="highVideo";
    static boolean highVideo(Context c){return sp(c).getBoolean(HIGH_VIDEO,false);}
    static boolean night(Context c){return sp(c).getBoolean(NIGHT,false);}

    // --- apply(k, v) : 저장 즉시 반영 (타입별 오버로드) ---

    static void apply(Context ctx, String key, int value) {
        sp(ctx).edit().putInt(key, value).apply();
    }

    static void apply(Context ctx, String key, float value) {
        sp(ctx).edit().putFloat(key, value).apply();
    }

    static void apply(Context ctx, String key, boolean value) {
        sp(ctx).edit().putBoolean(key, value).apply();
    }

    /** 모든 키를 기본값으로 되돌린다. */
    static boolean resetDefaults(Context ctx) {
        return sp(ctx).edit().clear().commit();
    }

    // --- 유틸 ---

    static int clampInt(int v, int lo, int hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    static float clampFloat(float v, float lo, float hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    /** speedMax를 허용 계단 중 가장 가까운 값으로 스냅. */
    static float snapSpeedMax(float v) {
        float best = SPEED_MAX_STEPS[0];
        float bestDist = Math.abs(v - best);
        for (float s : SPEED_MAX_STEPS) {
            float d = Math.abs(v - s);
            if (d < bestDist) { bestDist = d; best = s; }
        }
        return best;
    }
}
