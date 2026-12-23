// Modified by DroidPod to omit upstream build-time generators.
package core

type LanguageVariant int32

const (
	LanguageVariantStandard LanguageVariant = iota
	LanguageVariantJSX
)
