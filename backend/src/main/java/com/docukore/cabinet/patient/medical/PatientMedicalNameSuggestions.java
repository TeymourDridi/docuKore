package com.docukore.cabinet.patient.medical;

import com.docukore.infrastructure.web.InvalidQuery;

import java.util.List;

/** Small built-in lists for free-text name suggestions; these labels are not medical codes. */
enum PatientMedicalNameSuggestions
{
    /** English labels. */
    EN(List.of("Asthma", "Type 2 diabetes", "Hypertension", "Hypothyroidism", "Migraine"),
        List.of("Amoxicillin", "Penicillin", "Ibuprofen"), List.of("Peanut", "Egg", "Milk"),
        List.of("Pollen", "Dust mites", "Cat dander"), List.of("Latex", "Nickel")),
    /** French labels. */
    FR(List.of("Asthme", "Diabète de type 2", "Hypertension artérielle", "Hypothyroïdie", "Migraine"),
        List.of("Amoxicilline", "Pénicilline", "Ibuprofène"), List.of("Arachide", "Œuf", "Lait"),
        List.of("Pollen", "Acariens", "Squames de chat"), List.of("Latex", "Nickel")),
    /** Arabic labels. */
    AR(List.of("الربو", "السكري من النوع الثاني", "ارتفاع ضغط الدم", "قصور الغدة الدرقية", "الصداع النصفي"),
        List.of("أموكسيسيلين", "بنسلين", "إيبوبروفين"), List.of("الفول السوداني", "البيض", "الحليب"),
        List.of("حبوب اللقاح", "عث الغبار", "وبر القطط"), List.of("اللاتكس", "النيكل"));

    /** Built-in chronic condition names. */
    private final List<String> conditions;
    /** Built-in drug allergen names. */
    private final List<String> drugs;
    /** Built-in food allergen names. */
    private final List<String> foods;
    /** Built-in environmental allergen names. */
    private final List<String> environmental;
    /** Other built-in allergen names. */
    private final List<String> other;

    PatientMedicalNameSuggestions(List<String> conditions, List<String> drugs, List<String> foods,
                                  List<String> environmental, List<String> other)
    {
        this.conditions = conditions;
        this.drugs = drugs;
        this.foods = foods;
        this.environmental = environmental;
        this.other = other;
    }

    static PatientMedicalNameSuggestions forLanguage(String language)
    {
        if (language == null)
        {
            return EN;
        }
        return switch (language)
        {
            case "en" -> EN;
            case "fr" -> FR;
            case "ar" -> AR;
            default -> throw new InvalidQuery();
        };
    }

    List<String> conditions()
    {
        return conditions;
    }

    List<String> allergens(AllergenType type)
    {
        return switch (type)
        {
            case DRUG -> drugs;
            case FOOD -> foods;
            case ENVIRONMENTAL -> environmental;
            case OTHER -> other;
        };
    }
}
