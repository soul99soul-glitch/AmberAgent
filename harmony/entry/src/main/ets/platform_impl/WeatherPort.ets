// WeatherPort — weather_read 的 entry 实现
//
// HTTP:getAppContainer().httpClient(Open-Meteo forecast / geocoding 均为免 key GET)。
// 设备定位:前台请求 ohos.permission.APPROXIMATELY_LOCATION(仅近似定位;不单独申请
//   LOCATION——系统要求精确定位必须与近似同时申请),再 geoLocationManager.getCurrentLocation
//   (LOW_POWER,带 15s 超时)。天气只需城市级精度。
// 逆地理编码:geoLocationManager.getAddressesFromLocation(需设备有 Geocoder 服务;不可用
//   或超时 → null,域层回退"当前位置"/坐标)。
//
// module.json5 仅声明近似位置。天气和当前位置工具共用前台授权流程。
// 权限流程:先 checkAccessTokenSync(已授权直接用)→ requestPermissionsFromUser;若用户此前已拒绝
//   (dialogShownResults 全 false,系统不再弹首次授权框)→ requestPermissionOnSetting 二次引导
//   (与 DeviceSchedulePort 同口径);仍被拒 → permission_denied + 去设置里开启的提示。
// 后台:AppStorage 'appBackgrounded' 为 true 时不发起任何权限弹窗/定位,返回 not_foreground。
// context 复用 AppStorage 'abilityContext'(UIAbilityContext)。

import { geoLocationManager } from '@kit.LocationKit';
import { abilityAccessCtrl, bundleManager } from '@kit.AbilityKit';
import type { Context, Permissions, PermissionRequestResult } from '@kit.AbilityKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import type { BusinessError } from '@kit.BasicServicesKit';
import type { AbortSignalLike } from '@amber/deepread-domain';
import type { LocationWeatherPort, JsonObject, WeatherHttpResult, DeviceLocationResult } from '@amber/chat-domain';
import { getAppContainer } from '../di/AppContainer.ets';

const DOMAIN: number = 0x0001;
const TAG: string = 'WeatherPort';
const LOCATION_TIMEOUT_MS: number = 15000;
const GEOCODE_TIMEOUT_MS: number = 6000;
const PERMISSION_APPROX: Permissions = 'ohos.permission.APPROXIMATELY_LOCATION';
const ERR_LOCATION_SWITCH_OFF: number = 3301100;
const ERR_LOCATION_TIMEOUT: number = 3301200;
const ERR_LOCATION_SERVICE_UNAVAILABLE: number = 3301000;
const CURRENT_LOCATION_GEOCODE_TIMEOUT_MS: number = 4000;
const PERMISSION_SETTINGS_HINT: string =
  'Approximate location is not allowed. Ask the user to enable location for Amber in Settings > Apps > Amber > Permissions, then retry; or call weather_read with a city name instead.';
const NOT_FOREGROUND_REASON: string =
  'Amber is in the background, so the location permission dialog cannot be shown. Ask the user to bring Amber to the foreground and retry, or pass a city name.';

// 'zh' | 'en':Geocoder 只认这两类;BCP-47(zh-Hans-CN)等归一
const normalizeGeocoderLocale = (raw: string): string => raw.toLowerCase().startsWith('zh') ? 'zh' : 'en';

const isApproxGranted = (): boolean => {
  try {
    const info: bundleManager.BundleInfo = bundleManager.getBundleInfoForSelfSync(
      bundleManager.BundleFlag.GET_BUNDLE_INFO_WITH_APPLICATION);
    const atManager: abilityAccessCtrl.AtManager = abilityAccessCtrl.createAtManager();
    return atManager.checkAccessTokenSync(info.appInfo.accessTokenId, PERMISSION_APPROX)
      === abilityAccessCtrl.GrantStatus.PERMISSION_GRANTED;
  } catch (e) {
    hilog.debug(DOMAIN, TAG, 'checkAccessTokenSync failed: %{public}s', (e as BusinessError).message);
    return false;
  }
};

class HttpResult implements WeatherHttpResult {
  status: number;
  body: string;

  constructor(status: number, body: string) {
    this.status = status;
    this.body = body;
  }
}

class LocationOutcome implements DeviceLocationResult {
  ok: boolean;
  status: string;
  reason: string;
  latitude: number;
  longitude: number;

  constructor(ok: boolean, status: string, reason: string, latitude: number, longitude: number) {
    this.ok = ok;
    this.status = status;
    this.reason = reason;
    this.latitude = latitude;
    this.longitude = longitude;
  }
}

const failure = (status: string, reason: string): LocationOutcome =>
  new LocationOutcome(false, status, reason, 0, 0);

const LOCATION_TIMEOUT_ERROR_NAME: string = 'LocationTimeoutError';

function withTimeout<T>(task: Promise<T>, ms: number, message: string): Promise<T> {
  return new Promise<T>((resolve: (value: T) => void, reject: (reason: Error) => void): void => {
    const timer: number = setTimeout((): void => {
      const err: Error = new Error(message);
      err.name = LOCATION_TIMEOUT_ERROR_NAME;
      reject(err);
    }, ms);
    task.then((value: T): void => {
      clearTimeout(timer);
      resolve(value);
    }).catch((e: Error): void => {
      clearTimeout(timer);
      reject(e);
    });
  });
}

// Tool catalogs are rebuilt each turn. Keep one in-memory fix, gated by current access on every read.
interface CachedLocation {
  fix: geoLocationManager.Location;
  timestampMs: number;
  address?: geoLocationManager.GeoAddress;
  addressLocale?: string;
}
let lastLocation: CachedLocation | undefined;

const formatGeoAddress = (address: geoLocationManager.GeoAddress): string | null => {
  const firstDesc: string | undefined = address.descriptions?.[0]?.trim();
  if (firstDesc && firstDesc.length > 0) return firstDesc;
  const parts: string[] = [];
  const raw: Array<string | undefined> = [
    address.administrativeArea,
    address.locality,
    address.subLocality,
    address.roadName,
  ];
  for (let i: number = 0; i < raw.length; i++) {
    const segment: string = (raw[i] ?? '').trim();
    if (segment.length > 0 && (parts.length === 0 || parts[parts.length - 1] !== segment)) {
      parts.push(segment);
    }
  }
  if (parts.length > 0) return parts.join('');
  const place: string = (address.placeName ?? '').trim();
  return place.length > 0 ? place : null;
};

const locationError = (status: string): JsonObject => {
  if (status === 'permission_denied') return { ok: false, errorCode: 'permission_denied',
    permissionStatus: 'denied', message: '请在系统设置中允许 Amber 在使用期间访问位置信息。' };
  if (status === 'not_foreground') return { ok: false, errorCode: 'permission_restricted',
    permissionStatus: 'restricted', message: '请将 Amber 切回前台后再获取位置。' };
  if (status === 'location_disabled') return { ok: false, errorCode: 'location_services_disabled',
    permissionStatus: 'disabled', message: '请先在系统设置中开启定位服务。' };
  if (status === 'timeout') return { ok: false, errorCode: 'timeout', message: '定位超时，请稍后重试。' };
  return { ok: false, errorCode: 'unavailable', message: '暂时无法获取当前位置，请稍后重试。' };
};

class EntryWeatherPort implements LocationWeatherPort {
  private readonly geocoderLocale: string;

  constructor(geocoderLocale: string) {
    this.geocoderLocale = normalizeGeocoderLocale(geocoderLocale);
  }

  async fetchText(url: string, signal?: AbortSignalLike): Promise<WeatherHttpResult> {
    const headers: Record<string, string> = {};
    headers['Accept'] = 'application/json';
    const resp = await getAppContainer().httpClient.fetch({
      url: url,
      method: 'GET',
      headers: headers,
    }, { signal: signal });
    return new HttpResult(resp.status, resp.body);
  }

  private async checkLocationAccess(signal?: AbortSignalLike): Promise<LocationOutcome | null> {
    if (signal !== undefined && signal.aborted) return failure('location_unavailable', 'The request was cancelled.');
    if (AppStorage.get<boolean>('appBackgrounded') === true) {
      return failure('not_foreground', NOT_FOREGROUND_REASON);
    }
    if (!isApproxGranted()) {
      lastLocation = undefined;
      const context: Context | undefined = AppStorage.get<Context>('abilityContext');
      if (context === undefined) {
        return failure('location_unavailable', 'The app UI is not ready, so location permission cannot be requested.');
      }
      const atManager: abilityAccessCtrl.AtManager = abilityAccessCtrl.createAtManager();
      const perms: Permissions[] = [PERMISSION_APPROX];
      let granted: boolean = false;
      let dialogShown: boolean = true;
      try {
        const result: PermissionRequestResult = await atManager.requestPermissionsFromUser(context, perms);
        granted = result.authResults.length > 0 && result.authResults[0] === 0;
        const shown: boolean[] | undefined = result.dialogShownResults;
        dialogShown = shown === undefined || shown.some((v: boolean): boolean => v);
      } catch (e) {
        const err: BusinessError = e as BusinessError;
        hilog.warn(DOMAIN, TAG, 'location permission request failed: %{public}d %{public}s', err.code, err.message);
        return failure('permission_denied', `Location permission is unavailable: ${err.message}`);
      }
      if (!granted && !dialogShown && AppStorage.get<boolean>('appBackgrounded') === false) {
        // 用户此前已拒绝:系统不再弹首次授权框 → 权限设置弹框二次引导(API 12)
        try {
          const statuses: abilityAccessCtrl.GrantStatus[] = await atManager.requestPermissionOnSetting(context, perms);
          granted = statuses.length > 0 && statuses[0] === abilityAccessCtrl.GrantStatus.PERMISSION_GRANTED;
        } catch (e) {
          hilog.warn(DOMAIN, TAG, 'requestPermissionOnSetting failed: %{public}s', (e as BusinessError).message);
        }
      }
      if (!granted) return failure('permission_denied', PERMISSION_SETTINGS_HINT);
    }
    if (AppStorage.get<boolean>('appBackgrounded') === true) return failure('not_foreground', NOT_FOREGROUND_REASON);
    if (!geoLocationManager.isLocationEnabled()) {
      lastLocation = undefined;
      return failure('location_disabled', 'The device location switch is off.');
    }
    return null;
  }

  private readFix(timeoutMs: number, deadlineMs: number): Promise<geoLocationManager.Location> {
    const request: geoLocationManager.CurrentLocationRequest = {
      priority: geoLocationManager.LocationRequestPriority.LOW_POWER,
      timeoutMs: timeoutMs,
    };
    return withTimeout<geoLocationManager.Location>(
      geoLocationManager.getCurrentLocation(request), deadlineMs, 'Timed out waiting for a location fix.');
  }

  async locateDevice(signal?: AbortSignalLike): Promise<DeviceLocationResult> {
    try {
      const error = await this.checkLocationAccess(signal);
      if (error !== null) return error;
      const location = await this.readFix(LOCATION_TIMEOUT_MS, LOCATION_TIMEOUT_MS + 2000);
      return new LocationOutcome(true, '', '', location.latitude, location.longitude);
    } catch (e) {
      const err: BusinessError = e as BusinessError;
      hilog.warn(DOMAIN, TAG, 'getCurrentLocation failed: %{public}d %{public}s', err.code, err.message);
      if (err.code === ERR_LOCATION_SWITCH_OFF) {
        return failure('location_disabled', 'The device location switch is off.');
      }
      if (err.code === ERR_LOCATION_SERVICE_UNAVAILABLE) {
        return failure('location_unavailable', 'The location service is unavailable.');
      }
      return failure('location_unavailable', `Could not determine the current location: ${err.message}`);
    }
  }

  async currentLocation(refresh: boolean, includeAddress: boolean, signal?: AbortSignalLike): Promise<JsonObject> {
    try {
      if (AppStorage.get<boolean>('appBackgrounded') !== false) return locationError('not_foreground');
      const error = await this.checkLocationAccess(signal);
      if (error !== null) return locationError(error.status);
      if (signal?.aborted) return locationError('unavailable');
      const now = Date.now();
      let entry = lastLocation;
      const age = entry === undefined ? -1 : now - entry.timestampMs;
      const cached = !refresh && age >= 0 && age <= 60000;
      if (!cached || entry === undefined) {
        const fix = await this.readFix(8000, 8000);
        if (AppStorage.get<boolean>('appBackgrounded') !== false) return locationError('not_foreground');
        if (!isApproxGranted()) {
          lastLocation = undefined;
          return locationError('permission_denied');
        }
        const timestampMs: number = Number.isFinite(fix.timeStamp) && fix.timeStamp > 0 ? fix.timeStamp : Date.now();
        entry = { fix: fix, timestampMs: timestampMs };
        lastLocation = entry;
      }
      const fix = entry.fix;
      const result: JsonObject = {
        ok: true, latitude: fix.latitude, longitude: fix.longitude, coordinateSystem: 'wgs84',
        accuracyMeters: fix.accuracy, precision: 'approximate', timestamp: new Date(entry.timestampMs).toISOString(), cached,
      };
      if (includeAddress) {
        const cachedAddress = entry.addressLocale === this.geocoderLocale ? entry.address : undefined;
        const address = cachedAddress ?? await this.readAddress(fix.latitude, fix.longitude, CURRENT_LOCATION_GEOCODE_TIMEOUT_MS);
        if (address !== null) {
          entry.address = address;
          entry.addressLocale = this.geocoderLocale;
          result['country'] = address.countryName ?? null;
          result['province'] = address.administrativeArea ?? null;
          result['city'] = address.locality ?? address.subAdministrativeArea ?? null;
          result['district'] = address.subLocality ?? null;
          result['street'] = address.roadName ?? null;
          result['formattedAddress'] = formatGeoAddress(address);
        }
      }
      if (AppStorage.get<boolean>('appBackgrounded') !== false) return locationError('not_foreground');
      if (!isApproxGranted()) {
        lastLocation = undefined;
        return locationError('permission_denied');
      }
      return result;
    } catch (e) {
      if (e instanceof Error && e.name === LOCATION_TIMEOUT_ERROR_NAME) return locationError('timeout');
      const err = e as BusinessError;
      if (err.code === ERR_LOCATION_SWITCH_OFF) return locationError('location_disabled');
      if (err.code === ERR_LOCATION_TIMEOUT) return locationError('timeout');
      if (err.code === 201) return locationError('permission_denied');
      return locationError('unavailable');
    }
  }

  private async readAddress(latitude: number, longitude: number, timeoutMs: number):
    Promise<geoLocationManager.GeoAddress | null> {
    try {
      if (!geoLocationManager.isGeocoderAvailable()) return null;
      const request: geoLocationManager.ReverseGeoCodeRequest = {
        latitude: latitude,
        longitude: longitude,
        maxItems: 1,
        locale: this.geocoderLocale,
      };
      const addresses: geoLocationManager.GeoAddress[] = await withTimeout<geoLocationManager.GeoAddress[]>(
        geoLocationManager.getAddressesFromLocation(request), timeoutMs, 'Reverse geocoding timed out.');
      return addresses[0] ?? null;
    } catch (e) {
      hilog.info(DOMAIN, TAG, 'reverse geocode unavailable: %{public}s', (e as Error).message);
      return null;
    }
  }

  async reverseGeocode(latitude: number, longitude: number): Promise<string | null> {
    const a = await this.readAddress(latitude, longitude, GEOCODE_TIMEOUT_MS);
    if (a === null) return null;
    const city: string = a.locality ?? a.subAdministrativeArea ?? a.administrativeArea ?? '';
    if (city.length === 0) return a.placeName ?? null;
    const country: string = a.countryName ?? '';
    return country.length > 0 && country !== city ? `${city}, ${country}` : city;
  }
}

// geocoderLocale:'zh' | 'en' | BCP-47 皆可(构造时归一为 'zh' / 'en')
export const createEntryWeatherPort = (geocoderLocale: string): LocationWeatherPort => new EntryWeatherPort(geocoderLocale);
