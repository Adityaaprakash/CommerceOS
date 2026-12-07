@org.springframework.modulith.ApplicationModule(
        id = "payments",
        displayName = "Payments",
        allowedDependencies = {"tenancy :: application", "orders :: application", "orders :: domain", "shared :: *"})
package com.commerceos.payments;
