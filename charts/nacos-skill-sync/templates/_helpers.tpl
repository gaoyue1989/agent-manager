{{- define "nacos-skill-sync.name" -}}
{{- default .Chart.Name .Values.nameOverride | trunc 63 | trimSuffix "-" -}}
{{- end -}}

{{- define "nacos-skill-sync.fullname" -}}
{{- if .Values.fullnameOverride -}}
{{- .Values.fullnameOverride | trunc 63 | trimSuffix "-" -}}
{{- else -}}
{{- $name := default .Chart.Name .Values.nameOverride -}}
{{- if contains $name .Release.Name -}}
{{- .Release.Name | trunc 63 | trimSuffix "-" -}}
{{- else -}}
{{- printf "%s-%s" .Release.Name $name | trunc 63 | trimSuffix "-" -}}
{{- end -}}
{{- end -}}
{{- end -}}

{{- define "nacos-skill-sync.namespace" -}}
{{- default .Release.Namespace .Values.namespace -}}
{{- end -}}

{{- define "nacos-skill-sync.labels" -}}
helm.sh/chart: {{ printf "%s-%s" .Chart.Name .Chart.Version | replace "+" "_" | trunc 63 | trimSuffix "-" }}
app.kubernetes.io/name: {{ include "nacos-skill-sync.name" . }}
app.kubernetes.io/instance: {{ .Release.Name }}
app.kubernetes.io/managed-by: {{ .Release.Service }}
{{- end -}}

{{- define "nacos-skill-sync.selectorLabels" -}}
app.kubernetes.io/name: {{ include "nacos-skill-sync.name" . }}
app.kubernetes.io/instance: {{ .Release.Name }}
{{- end -}}

{{- define "nacos-skill-sync.validate" -}}
{{- $_ := include "nacos-skill-sync.decimalInt" (list "maxBatch" .Values.maxBatch) -}}
{{- $_ := include "nacos-skill-sync.decimalInt" (list "maxBatchBytes" .Values.maxBatchBytes) -}}
{{- $_ := include "nacos-skill-sync.decimalInt" (list "maxZipBytes" .Values.maxZipBytes) -}}
{{- if gt (int .Values.replicas) 1 -}}
{{- fail "replicas must be 1 (single writer: cursor has no CAS)" -}}
{{- end -}}
{{- if not .Values.control.url -}}
{{- fail "control.url is required" -}}
{{- end -}}
{{- if and .Values.proxy.baseUrl (not .Values.proxy.existingSecret) -}}
{{- if not .Values.proxy.username -}}
{{- fail "proxy.username is required when proxy.baseUrl is set and proxy.existingSecret is empty" -}}
{{- end -}}
{{- if not .Values.proxy.password -}}
{{- fail "proxy.password is required when proxy.baseUrl is set and proxy.existingSecret is empty" -}}
{{- end -}}
{{- end -}}
{{- end -}}

{{- define "nacos-skill-sync.warnings" -}}
{{- $warnings := list -}}
{{- if and .Values.proxy.baseUrl (or (contains "ingress" .Values.proxy.baseUrl) (not (contains ".svc.cluster.local" .Values.proxy.baseUrl))) -}}
{{- $warnings = append $warnings "proxy.baseUrl is not an in-cluster service address: GET body forwarding must be verified" -}}
{{- end -}}
{{- $proxySeconds := include "nacos-skill-sync.durationSeconds" (.Values.proxy.timeout | default "30s") | float64 -}}
{{- if le $proxySeconds 20.0 -}}
{{- $warnings = append $warnings "proxy.timeout must be greater than 20s: it only applies when the env fallback is used, the page config takes precedence" -}}
{{- end -}}
{{- if not .Values.proxy.baseUrl -}}
{{- $warnings = append $warnings "proxy.baseUrl is empty: the syncer idles until the page config (/admin/skill-sync) is saved" -}}
{{- end -}}
{{- $warnings = append $warnings "proxy.* is fallback only: it is ignored as soon as the page config (/admin/skill-sync) exists" -}}
{{- join "; " $warnings -}}
{{- end -}}

{{- define "nacos-skill-sync.durationSeconds" -}}
{{- $raw := . | toString | trim -}}
{{- $token := `[0-9]+(\.[0-9]+)?(ns|us|µs|μs|ms|s|m|h)` -}}
{{- if not (regexMatch (printf "^(%s)+$" $token) $raw) -}}
{{- fail (printf "proxy.timeout must be a duration such as 30s or 1m, got %q" $raw) -}}
{{- end -}}
{{- $units := dict "ns" 0.000000001 "us" 0.000001 "µs" 0.000001 "μs" 0.000001 "ms" 0.001 "s" 1.0 "m" 60.0 "h" 3600.0 -}}
{{- $total := 0.0 -}}
{{- range (regexFindAll $token $raw -1) -}}
{{- $number := regexReplaceAll "[^0-9.]" . "" | float64 -}}
{{- $unit := regexReplaceAll "[0-9.]" . "" -}}
{{- $total = addf $total (mulf $number (index $units $unit)) -}}
{{- end -}}
{{- printf "%.9f" $total -}}
{{- end -}}

{{- define "nacos-skill-sync.proxyEnvEnabled" -}}
{{- if or .Values.proxy.baseUrl .Values.proxy.existingSecret -}}true{{- end -}}
{{- end -}}

{{- define "nacos-skill-sync.metricsPort" -}}
{{- regexReplaceAll "^.*:" .Values.httpAddr "" -}}
{{- end -}}

{{- define "nacos-skill-sync.decimalInt" -}}
{{- $name := index . 0 -}}
{{- $raw := index . 1 -}}
{{- if or (kindIs "int" $raw) (kindIs "int32" $raw) (kindIs "int64" $raw) (kindIs "uint64" $raw) -}}
{{- printf "%d" (int64 $raw) -}}
{{- else if kindIs "float64" $raw -}}
{{- $int := int64 $raw -}}
{{- if ne (float64 $int) (float64 $raw) -}}
{{- fail (printf "%s must be an integer, got %v: pass a plain integer (for example maxBatchBytes=%d)" $name $raw 33554432) -}}
{{- end -}}
{{- printf "%d" $int -}}
{{- else if kindIs "string" $raw -}}
{{- if not (regexMatch "^[0-9]+$" $raw) -}}
{{- fail (printf "%s must be a plain decimal integer, got %q: exponent and fraction forms are rejected" $name $raw) -}}
{{- end -}}
{{- $raw -}}
{{- else -}}
{{- fail (printf "%s must be a plain decimal integer, got %v" $name $raw) -}}
{{- end -}}
{{- end -}}

{{- define "nacos-skill-sync.proxySecretName" -}}
{{- .Values.proxy.existingSecret | default (include "nacos-skill-sync.fullname" .) -}}
{{- end -}}

{{- define "nacos-skill-sync.controlSecretName" -}}
{{- .Values.control.existingSecret | default (include "nacos-skill-sync.fullname" .) -}}
{{- end -}}
