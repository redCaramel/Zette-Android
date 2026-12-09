package kr.ac.ssu.zette.ui.activity;

import android.annotation.SuppressLint;
import android.location.Location;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextWatcher;
import android.text.style.ForegroundColorSpan;
import android.text.style.TextAppearanceSpan;
import android.util.Log;
import android.view.View;
import android.view.inputmethod.InputMethodManager;
import android.widget.Toast;

import androidx.activity.EdgeToEdge;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.StringRes;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;

import com.google.android.material.datepicker.CalendarConstraints;
import com.google.android.material.datepicker.DateValidatorPointForward;
import com.google.android.material.datepicker.MaterialDatePicker;
import com.google.android.material.timepicker.MaterialTimePicker;
import com.google.android.material.timepicker.TimeFormat;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

import kr.ac.ssu.zette.R;
import kr.ac.ssu.zette.data.local.Settings;
import kr.ac.ssu.zette.data.local.SettingsStore;
import kr.ac.ssu.zette.data.local.ZetteData;
import kr.ac.ssu.zette.databinding.ActivityNewScheduleBinding;
import kr.ac.ssu.zette.dto.ComputedRoute;
import kr.ac.ssu.zette.dto.Place;
import kr.ac.ssu.zette.dto.Schedule;
import kr.ac.ssu.zette.module.GpsReader;
import kr.ac.ssu.zette.route.KakaoRouteRepository;
import kr.ac.ssu.zette.route.RouteCallback;
import kr.ac.ssu.zette.route.RouteResult;
import kr.ac.ssu.zette.route.model.PlaceSearchResponse;
import kr.ac.ssu.zette.ui.BufferDialogs;
import kr.ac.ssu.zette.ui.Loading;
import kr.ac.ssu.zette.ui.Network;
import kr.ac.ssu.zette.ui.adapter.PlaceSearchAdapter;

public class NewScheduleActivity extends AppCompatActivity {

    private static final String TAG = "destination";   // 장소 검색·예상 경로 로그
    private static final long SEARCH_DELAY_MS = 300;      // 입력이 멈춘 뒤 검색할 때까지
    private static final long LOCATION_TIMEOUT_MS = 5_000;
    private static final int MAX_SEARCH_RESULTS = 3;

    private static final String TAG_DATE_PICKER = "date_picker";
    private static final String TAG_TIME_PICKER = "time_picker";

    private static final DateTimeFormatter DATE_FORMAT =
            DateTimeFormatter.ofPattern("M월 d일 (E)", Locale.KOREAN);
    private static final DateTimeFormatter TIME_FORMAT =
            DateTimeFormatter.ofPattern("a h:mm", Locale.KOREAN);

    protected ActivityNewScheduleBinding binding;
    private PlaceSearchAdapter searchAdapter;
    private final Handler searchHandler = new Handler(Looper.getMainLooper());
    @Nullable
    private Runnable pendingSearch;
    private final KakaoRouteRepository routes = new KakaoRouteRepository();
    // 출발지 (지금 위치). 장소 검색 정렬과 예상 소요 시간에 쓴다
    @Nullable
    private Location here;
    private boolean locating;
    // 늦게 온 응답을 버리기 위한 요청 번호
    private int searchRequest;
    private int estimateRequest;
    // 예상 경로 카드에 보여준 소요 시간. 저장할 때 일정의 계산 결과로 같이 넣는다
    @Nullable
    private Integer estimatedMinutes;
    // 마지막 경로 응답. 경로 설정 칩을 바꾸면 다시 부르지 않고 여기서 고른다
    @Nullable
    private RouteResult lastRoute;

    protected LocalDate date;
    protected LocalTime arrivalTime;
    @Nullable
    protected Place selectedPlace;

    private int appliedBuffer;           // 저장할 도착 여유 (분)
    @Nullable
    private Integer customBuffer;        // [직접 정하기]로 정한 값. 칩에 "N분"으로 남는다

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        EdgeToEdge.enable(this);
        binding = ActivityNewScheduleBinding.inflate(getLayoutInflater());
        setContentView(binding.getRoot());
        ViewCompat.setOnApplyWindowInsetsListener(binding.main, (v, insets) -> {
            Insets systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars());
            Insets ime = insets.getInsets(WindowInsetsCompat.Type.ime());
            v.setPadding(systemBars.left, systemBars.top, systemBars.right,
                    Math.max(systemBars.bottom, ime.bottom));
            return insets;
        });

        binding.btnBack.setOnClickListener(v -> getOnBackPressedDispatcher().onBackPressed());

        setupDateTime();
        setupPlaceSearch();
        setupRouteSettings();
        renderNonSupport(false);
        readLocation();

        onSetupMode();
        binding.btnSave.setOnClickListener(v -> save());

        // 04-E: 작성 중 연결이 끊기면 화면 전체 비활성 + 맨 위 배너. 다시 연결되면 풀린다
        binding.networkBanner.tvBanner.setText(offlineMessage());
        binding.networkBanner.btnRetry.setOnClickListener(v -> Network.get(this).recheck());
        Network.get(this).observe(this, this::renderOnline);
    }

    // 하위 화면(새 루틴)이 같은 폼을 자기 모드로 바꾸는 자리
    protected void onSetupMode() {
    }

    protected void save() {
        saveSchedule();
    }

    // 수정 화면이 기존 값으로 폼을 채운다. date 가 null 이면 날짜는 그대로 둔다 (루틴)
    protected void fillForm(@Nullable String name, @Nullable LocalDate date, @NonNull LocalTime time,
                            @Nullable Place place, @Nullable Schedule.RouteType routeType, int arrivalBuffer) {
        binding.etName.setText(name);
        if (date != null) this.date = date;
        arrivalTime = time;
        renderDateTime();

        if (place != null) {
            selectedPlace = place;
            searchAdapter.setSelectedPlaceId(place.id);
            renderSelectedPlace();
            loadEstimatedRoute();
        }
        if (routeType != null) binding.chipGroupRouteType.check(routeChipId(routeType));
        renderBuffer(arrivalBuffer);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        cancelPendingSearch();
        estimateRequest++;
    }

    // 지금 위치를 한 번 읽는다 (권한·GPS 가 없으면 위치 없이 검색하고 예상 시간은 숨긴다)
    private void readLocation() {
        locating = true;
        GpsReader gps = new GpsReader(this);
        new Thread(() -> {
            GpsReader.Result result = gps.read(LOCATION_TIMEOUT_MS);
            Log.d(TAG, "현재 위치 " + (result.isSuccess() ? "읽음" : "실패 (코드 " + result.code + ")"));
            searchHandler.post(() -> {
                if (isDestroyed()) return;
                locating = false;
                here = result.location;
                if (selectedPlace != null && estimatedMinutes == null) loadEstimatedRoute();
            });
        }, "new-schedule-location").start();
    }

    private void setupDateTime() {
        LocalDateTime nextHour = LocalDateTime.now().truncatedTo(ChronoUnit.HOURS).plusHours(1);
        date = nextHour.toLocalDate();
        arrivalTime = nextHour.toLocalTime();
        renderDateTime();

        View.OnClickListener openDatePicker = v -> showDatePicker();
        View.OnClickListener openTimePicker = v -> showTimePicker();

        binding.etDate.setOnClickListener(openDatePicker);
        binding.tilDate.setEndIconOnClickListener(openDatePicker);
        binding.etTime.setOnClickListener(openTimePicker);
        binding.tilTime.setEndIconOnClickListener(openTimePicker);
    }

    private void showDatePicker() {
        showDatePicker(date, true, picked -> {
            date = picked;
            renderDateTime();
        });
    }

    // futureOnly: 오늘 이전 날짜를 막는다 (일정 날짜). 루틴의 반복 일은 날짜만 고르므로 false.
    // 입력 모드 토글 id는 Material의 private 리소스라 R로 참조할 수 없어 이름으로 찾는다. 버전업 때 사라지면 0이라 토글만 다시 보인다.
    @SuppressLint("DiscouragedApi")
    protected void showDatePicker(@NonNull LocalDate initial, boolean futureOnly,
                                  @NonNull Consumer<LocalDate> onPicked) {
        if (getSupportFragmentManager().findFragmentByTag(TAG_DATE_PICKER) != null) return;

        long todayUtc = LocalDate.now().atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli();
        long selectionUtc = initial.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli();
        CalendarConstraints.Builder constraintsBuilder = new CalendarConstraints.Builder().setOpenAt(selectionUtc);
        if (futureOnly) {
            constraintsBuilder.setStart(todayUtc).setValidator(DateValidatorPointForward.from(todayUtc));
        }
        CalendarConstraints constraints = constraintsBuilder.build();

        MaterialDatePicker<Long> picker = MaterialDatePicker.Builder.datePicker()
                .setTheme(R.style.ThemeOverlay_Zette_DatePicker)
                .setTitleText(R.string.picker_date_title)
                .setSelection(selectionUtc)
                .setCalendarConstraints(constraints)
                .setPositiveButtonText(R.string.picker_ok)
                .setNegativeButtonText(R.string.picker_cancel)
                .build();
        picker.addOnPositiveButtonClickListener(selection ->
                onPicked.accept(Instant.ofEpochMilli(selection).atZone(ZoneOffset.UTC).toLocalDate()));
        picker.getViewLifecycleOwnerLiveData().observe(this, owner -> {
            if (owner == null) return;
            int toggleId = getResources().getIdentifier("mtrl_picker_header_toggle", "id", getPackageName());
            View toggle = toggleId == 0 ? null : picker.requireView().findViewById(toggleId);
            if (toggle != null) toggle.setVisibility(View.GONE);
        });
        picker.show(getSupportFragmentManager(), TAG_DATE_PICKER);
    }

    private void showTimePicker() {
        if (getSupportFragmentManager().findFragmentByTag(TAG_TIME_PICKER) != null) return;

        SpannableStringBuilder title = new SpannableStringBuilder(getString(R.string.picker_time_title));
        int helperStart = title.length() + 1;

        MaterialTimePicker picker = new MaterialTimePicker.Builder()
                .setTheme(R.style.ThemeOverlay_Zette_TimePicker)
                .setTimeFormat(TimeFormat.CLOCK_12H)
                .setInputMode(MaterialTimePicker.INPUT_MODE_CLOCK)
                .setHour(arrivalTime.getHour())
                .setMinute(arrivalTime.getMinute())
                .setTitleText(title)
                .setPositiveButtonText(R.string.picker_ok)
                .setNegativeButtonText(R.string.picker_cancel)
                .build();
        picker.addOnPositiveButtonClickListener(v -> {
            arrivalTime = LocalTime.of(picker.getHour(), picker.getMinute());
            renderDateTime();
        });
        picker.show(getSupportFragmentManager(), TAG_TIME_PICKER);
    }

    private void renderDateTime() {
        binding.etDate.setText(date.format(DATE_FORMAT));
        binding.etTime.setText(arrivalTime.format(TIME_FORMAT));
    }

    private void setupPlaceSearch() {
        searchAdapter = new PlaceSearchAdapter(this::selectPlace);
        binding.rvSearchResults.setAdapter(searchAdapter);

        binding.etSearch.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                onSearchQueryChanged(s.toString().trim());
            }
        });
        binding.btnSearchClear.setOnClickListener(v -> binding.etSearch.setText(null));

        renderSelectedPlace();
    }

    private void onSearchQueryChanged(@NonNull String query) {
        cancelPendingSearch();
        binding.btnSearchClear.setVisibility(binding.etSearch.length() > 0 ? View.VISIBLE : View.GONE);

        if (query.isEmpty()) {
            binding.cardSearchResults.setVisibility(View.GONE);
            searchAdapter.submitList(Collections.emptyList());
            return;
        }

        binding.cardSearchResults.setVisibility(View.VISIBLE);
        binding.layoutSearchLoading.setVisibility(View.VISIBLE);
        Loading.pulse(binding.layoutSearchLoading);
        binding.rvSearchResults.setVisibility(View.GONE);

        pendingSearch = () -> {
            pendingSearch = null;
            int request = ++searchRequest;
            Location origin = here;
            Log.d(TAG, "장소 검색 요청 #" + request + " \"" + query + "\" (현재 위치 " + (origin != null ? "있음" : "없음") + ")");
            routes.searchPlace(query, origin == null ? null : origin.getLongitude(),
                    origin == null ? null : origin.getLatitude(), new KakaoRouteRepository.PlaceCallback() {
                        @Override
                        public void onSuccess(PlaceSearchResponse result) {
                            Log.d(TAG, "장소 검색 응답 #" + request + ": "
                                    + (result.documents == null ? "documents 없음" : result.documents.size() + "건"));
                            showSearchResults(request, toPlaces(result));
                        }

                        @Override
                        public void onError(String message) {
                            Log.w(TAG, "장소 검색 실패 #" + request + ": " + message);
                            showSearchResults(request, Collections.emptyList());
                        }
                    });
        };
        searchHandler.postDelayed(pendingSearch, SEARCH_DELAY_MS);
    }

    private void showSearchResults(int request, @NonNull List<Place> results) {
        if (isDestroyed() || request != searchRequest) {   // 그 사이 검색어가 바뀜
            Log.d(TAG, "장소 검색 결과 버림 #" + request + " (최신 #" + searchRequest + ")");
            return;
        }
        Log.d(TAG, "장소 검색 결과 표시 #" + request + ": " + results.size() + "건");
        searchAdapter.submitList(results);
        binding.layoutSearchLoading.setVisibility(View.GONE);
        Loading.stopPulse(binding.layoutSearchLoading);
        binding.rvSearchResults.setVisibility(View.VISIBLE);
    }

    @NonNull
    private static List<Place> toPlaces(@NonNull PlaceSearchResponse response) {
        List<Place> places = new ArrayList<>();
        if (response.documents == null) return places;
        for (PlaceSearchResponse.Document d : response.documents) {
            if (places.size() == MAX_SEARCH_RESULTS) break;
            try {
                String address = d.road_address_name == null || d.road_address_name.isEmpty()
                        ? d.address_name : d.road_address_name;
                Integer distance = d.distance == null || d.distance.isEmpty() ? null : Integer.valueOf(d.distance);
                places.add(new Place(d.id, d.place_name, address, d.lat(), d.lng(), distance));
                Log.d(TAG, "  " + d.place_name + " | " + address + " | " + distance + "m");
            } catch (RuntimeException e) {
                Log.w(TAG, "좌표가 잘못된 장소를 건너뜁니다: " + d.id);
            }
        }
        return places;
    }

    private void cancelPendingSearch() {
        searchRequest++;
        if (pendingSearch != null) {
            searchHandler.removeCallbacks(pendingSearch);
            pendingSearch = null;
        }
        Loading.stopPulse(binding.layoutSearchLoading);
    }

    private void selectPlace(@NonNull Place place) {
        Log.d(TAG, "장소 선택: " + place.name + " (" + place.lat + ", " + place.lng + ")");
        selectedPlace = place;
        searchAdapter.setSelectedPlaceId(place.id);
        renderSelectedPlace();
        hideKeyboard();
        loadEstimatedRoute();
    }

    private void renderSelectedPlace() {
        boolean hasPlace = selectedPlace != null;
        binding.layoutSelectedPlace.setSelected(hasPlace);
        binding.ivSelectedPlace.setImageResource(hasPlace ? R.drawable.ic_place : R.drawable.ic_add_location_alt);
        binding.ivSelectedPlaceCheck.setVisibility(hasPlace ? View.VISIBLE : View.GONE);
        binding.tvSelectedPlaceName.setVisibility(hasPlace ? View.VISIBLE : View.GONE);

        if (hasPlace) {
            binding.tvSelectedPlaceName.setText(selectedPlace.name);
            binding.tvSelectedPlaceAddress.setText(selectedPlace.address);
            binding.tvSelectedPlaceAddress.setTextAppearance(R.style.TextAppearance_Zette_Caption);
        } else {
            binding.tvSelectedPlaceAddress.setText(R.string.new_schedule_selected_place_empty);
            binding.tvSelectedPlaceAddress.setTextAppearance(R.style.TextAppearance_Zette_Body);
        }
        binding.tvSelectedPlaceAddress.setTextColor(getColor(R.color.text_secondary));
    }

    @Nullable
    public Place getSelectedPlace() {
        return selectedPlace;
    }

    private void setupRouteSettings() {
        binding.chipBuffer5.setText(getString(R.string.new_schedule_buffer_minutes, 5));
        binding.chipBuffer10.setText(getString(R.string.new_schedule_buffer_minutes, 10));

        // 없음/5/10 칩을 고르면 그 값이 적용값. [직접 정하기]는 다이얼로그에서 적용해야 바뀐다 (Figma 15-2·15-3)
        binding.chipGroupRouteType.setOnCheckedStateChangeListener((group, ids) -> {
            RouteResult route = lastRoute;
            if (route == null) return;
            estimatedMinutes = minutesFor(route);
            setEstimatedRoute(estimatedMinutes);
        });
        binding.chipGroupArrivalBuffer.setOnCheckedStateChangeListener((group, ids) -> {
            int checked = group.getCheckedChipId();
            if (checked == R.id.chip_buffer_none) appliedBuffer = 0;
            else if (checked == R.id.chip_buffer_5) appliedBuffer = 5;
            else if (checked == R.id.chip_buffer_10) appliedBuffer = 10;
        });
        binding.chipBufferCustom.setCloseIconContentDescription(getString(R.string.buffer_edit));
        binding.chipBufferCustom.setOnClickListener(v -> openCustomBuffer());
        binding.chipBufferCustom.setOnCloseIconClickListener(v -> openCustomBuffer());

        Settings settings = SettingsStore.getInstance(this).get();
        binding.chipGroupRouteType.check(routeChipId(settings.defaultRouteType));
        renderBuffer(settings.defaultArrivalBufferMinutes);
    }

    // 직접 정하기 다이얼로그 안내 문구 ("이 일정에만" / 루틴 화면은 "이 루틴에만")
    @StringRes
    protected int customBufferMessage() {
        return R.string.buffer_custom_message_schedule;
    }

    private void openCustomBuffer() {
        BufferDialogs.showCustom(this, customBuffer != null ? customBuffer : BufferDialogs.CUSTOM_START,
                customBufferMessage(), this::renderBuffer, () -> renderBuffer(appliedBuffer));
    }

    // 없음/5/10분은 그 칩을, 나머지 값은 [N분 ✎] 칩을 고른다
    private void renderBuffer(int minutes) {
        appliedBuffer = minutes;
        if (minutes != 0 && minutes != 5 && minutes != 10) {
            customBuffer = minutes;
            binding.chipBufferCustom.setText(getString(R.string.new_schedule_buffer_minutes, minutes));
            binding.chipBufferCustom.setCloseIconVisible(true);
        }
        binding.chipGroupArrivalBuffer.check(bufferChipId(minutes));
    }

    @NonNull
    public Schedule.RouteType getSelectedRouteType() {
        int checkedId = binding.chipGroupRouteType.getCheckedChipId();
        if (checkedId == R.id.chip_route_min_walk) return Schedule.RouteType.MinWalk;
        if (checkedId == R.id.chip_route_min_transfer) return Schedule.RouteType.MinTransfer;
        return Schedule.RouteType.MinTime;
    }

    private static int routeChipId(@NonNull Schedule.RouteType routeType) {
        switch (routeType) {
            case MinWalk:
                return R.id.chip_route_min_walk;
            case MinTransfer:
                return R.id.chip_route_min_transfer;
            case MinTime:
            default:
                return R.id.chip_route_min_time;
        }
    }

    private static int bufferChipId(int minutes) {
        switch (minutes) {
            case 0:
                return R.id.chip_buffer_none;
            case 5:
                return R.id.chip_buffer_5;
            case 10:
                return R.id.chip_buffer_10;
            default:
                return R.id.chip_buffer_custom;
        }
    }

    // 비어 있으면 입력칸에 오류를 띄우고 null
    @Nullable
    protected String requireName(int errorRes) {
        CharSequence nameText = binding.etName.getText();
        String name = nameText == null ? "" : nameText.toString().trim();
        if (name.isEmpty()) {
            binding.tilName.setError(getString(errorRes));
            return null;
        }
        binding.tilName.setError(null);
        return name;
    }

    // 선택 안 했으면 안내하고 null. 검색 화면용 거리 값은 저장하지 않는다.
    @Nullable
    protected Place requirePlace() {
        if (selectedPlace == null) {
            Toast.makeText(this, R.string.new_schedule_place_required, Toast.LENGTH_SHORT).show();
            return null;
        }
        return new Place(selectedPlace.id, selectedPlace.name, selectedPlace.address,
                selectedPlace.lat, selectedPlace.lng, null);
    }

    private void saveSchedule() {
        String name = requireName(R.string.new_schedule_name_required);
        if (name == null) return;
        Place place = requirePlace();
        if (place == null) return;

        Schedule schedule = new Schedule(0, name, date, arrivalTime, place,
                getSelectedRouteType(), getSelectedArrivalBuffer());
        schedule.computed = computedFor(estimatedMinutes);
        Log.d("route", "save new: " + (schedule.computed != null
                ? "예상 출발 " + schedule.computed.expectedDeparture + ", 이동 " + estimatedMinutes + "분"
                : "소요 시간 없음 → 출발 시각 비워 저장 (위치 " + (here == null ? (locating ? "읽는 중" : "없음") : "있음")
                  + ", 경로 요청 " + (selectedPlace == null ? "-" : "응답 전이거나 실패") + ")"));

        binding.btnSave.setEnabled(false);
        ZetteData.get(this).schedules.addSchedule(schedule, key -> {
            if (isFinishing() || isDestroyed()) return;
            if (key == null) {
                binding.btnSave.setEnabled(true);
                Toast.makeText(this, R.string.new_schedule_save_failed, Toast.LENGTH_SHORT).show();
                return;
            }
            finish();
        });
    }

    public int getSelectedArrivalBuffer() {
        return appliedBuffer;
    }

    // 저장할 계산 결과: 소요 시간과, 지금 폼의 도착 시각·여유로 거꾸로 잡은 예상 출발 시각
    // 실제 출발 시각은 출발 추적 서비스가 다시 계산해 덮어쓴다
    @Nullable
    protected ComputedRoute computedFor(@Nullable Integer travelMinutes) {
        if (travelMinutes == null) return null;
        LocalDateTime departure = LocalDateTime.of(date, arrivalTime)
                .minusMinutes(getSelectedArrivalBuffer() + travelMinutes);
        return new ComputedRoute(departure, travelMinutes, null, LocalDateTime.now());
    }

    @Nullable
    protected Integer getEstimatedMinutes() {
        return estimatedMinutes;
    }

    // 실시간 도착 API 가 서울 버스·지하철이라 서울 장소만 지원으로 본다
    // shortcut: 실제로는 첫 승차 정류장이 서울이어야 한다. 출발지는 그날 위치라 목적지 주소로 판정. 지원 지역 API 가 생기면 교체
    static boolean supportsRealtime(@NonNull Place place) {
        return place.address != null && place.address.startsWith("서울");
    }

    private void renderNonSupport(boolean nonSupport) {
        binding.layoutNonsupportBand.setVisibility(nonSupport ? View.VISIBLE : View.GONE);
        binding.tvEstimatedLabel.setText(nonSupport
                ? R.string.new_schedule_estimate_label_reference
                : R.string.new_schedule_estimate_label);
    }

    @StringRes
    protected int offlineMessage() {
        return R.string.network_no_create_schedule;
    }

    private void renderOnline(boolean online) {
        binding.networkBanner.getRoot().setVisibility(online ? View.GONE : View.VISIBLE);
        binding.offlineBlock.setVisibility(online ? View.GONE : View.VISIBLE);
        binding.scrollContent.setAlpha(online ? 1f : 0.38f);
        binding.btnSave.setEnabled(online);
        if (!online) hideKeyboard();
    }

    // 예상 경로 카드에 "불러오는 중…"을 띄우고 지금 위치 → 장소 소요 시간을 받아온다
    protected void loadEstimatedRoute() {
        int request = ++estimateRequest;
        estimatedMinutes = null;
        lastRoute = null;
        Place place = selectedPlace;
        if (place == null) return;
        boolean supported = supportsRealtime(place);
        Log.d(TAG, "실시간 도착 지원: " + (supported ? "예" : "아니오") + " (주소 " + place.address + ")");
        renderNonSupport(!supported);
        binding.tvEstimatedValue.setVisibility(View.GONE);
        binding.layoutEstimatedLoading.getRoot().setVisibility(View.VISIBLE);
        binding.cardEstimatedRoute.setVisibility(View.VISIBLE);
        Location origin = here;
        if (origin == null) {
            Log.d(TAG, "예상 경로 대기: 현재 위치 " + (locating ? "읽는 중" : "없음, 카드 숨김"));
            if (!locating) setEstimatedRoute(null);   // 위치를 못 읽음: 카드를 숨긴다
            return;                                    // 읽는 중이면 readLocation 이 다시 부른다
        }
        Log.d(TAG, "예상 경로 요청 #" + request + " 출발 (" + origin.getLatitude() + ", " + origin.getLongitude()
                + ") → " + place.name + " (" + place.lat + ", " + place.lng + ")");
        routes.getTransitRoute(origin.getLongitude(), origin.getLatitude(), place.lng, place.lat,
                new RouteCallback() {
                    @Override
                    public void onSuccess(RouteResult result) {
                        if (isDestroyed() || request != estimateRequest) return;
                        lastRoute = result;
                        estimatedMinutes = minutesFor(result);
                        Log.d(TAG, "예상 경로 응답 #" + request + ": " + estimatedMinutes + "분 · " + result);
                        setEstimatedRoute(estimatedMinutes);
                    }

                    @Override
                    public void onError(String message) {
                        if (isDestroyed() || request != estimateRequest) return;
                        // 경로 실패는 지원 지역과 무관하다 (출발 위치·네트워크 문제일 수 있음). 카드만 숨긴다
                        Log.w(TAG, "예상 경로 실패 #" + request + ": " + message);
                        setEstimatedRoute(null);
                    }
                });
    }

    // 서비스와 같은 기준: 경로 설정으로 고른 경로 + 정류장 대기 여유
    private int minutesFor(@NonNull RouteResult result) {
        java.util.List<RouteResult> all = new java.util.ArrayList<>();
        all.add(result);
        all.addAll(result.getAlternatives());
        RouteResult chosen = kr.ac.ssu.zette.module.CheckerThread.RouteResult.preferred(all, getSelectedRouteType());
        return (int) ((kr.ac.ssu.zette.module.CheckerThread.estimateTravelMillis(chosen) + 59_999L) / 60_000L);
    }

    public void setEstimatedRoute(@Nullable Integer travelMinutes) {
        binding.layoutEstimatedLoading.getRoot().setVisibility(View.GONE);
        binding.tvEstimatedValue.setVisibility(View.VISIBLE);
        if (travelMinutes == null) {
            binding.cardEstimatedRoute.setVisibility(View.GONE);
            return;
        }
        binding.tvEstimatedValue.setText(getString(R.string.new_schedule_estimate_value, travelMinutes));
        binding.cardEstimatedRoute.setVisibility(View.VISIBLE);
    }

    public void setEstimatedRouteLabel(@NonNull CharSequence label) {
        binding.tvEstimatedLabel.setText(label);
    }

    private void hideKeyboard() {
        InputMethodManager imm = getSystemService(InputMethodManager.class);
        if (imm != null) {
            imm.hideSoftInputFromWindow(binding.etSearch.getWindowToken(), 0);
        }
        binding.etSearch.clearFocus();
    }
}
